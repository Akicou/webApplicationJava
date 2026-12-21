package webapp;

import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Thin JDBC helper with a small connection pool. Works with any JDBC driver on the classpath, e.g.
 * {@code jdbc:sqlite:app.db}, {@code jdbc:postgresql://host/db}, {@code jdbc:sqlserver://host;databaseName=db}.
 * Rows come back as {@code Map<String,Object>} (column label to value), ready for {@link Response#json}.
 * Thread-safe; every call borrows a pooled connection unless inside {@link #transaction}.
 */
public final class Db implements AutoCloseable {
    @FunctionalInterface
    public interface Work<T> { T run(Db tx) throws Exception; }

    private final String url; private final Properties props;
    private final Connection fixed; // set only for the Db handed to a transaction
    private final ConcurrentLinkedQueue<Connection> idle;
    private final AtomicInteger idleCount;
    private final int maxIdle;
    private volatile boolean closed;

    private Db(String url, Properties props, Connection fixed, int maxIdle) {
        this.url = url; this.props = props; this.fixed = fixed; this.maxIdle = maxIdle;
        this.idle = new ConcurrentLinkedQueue<>(); this.idleCount = new AtomicInteger();
    }

    public static Db connect(String jdbcUrl) { return connect(jdbcUrl, null, null); }

    /** Opens (and tests) a connection right away so bad URLs or credentials fail fast. */
    public static Db connect(String jdbcUrl, String user, String password) {
        Properties p = new Properties();
        if (user != null) p.setProperty("user", user);
        if (password != null) p.setProperty("password", password);
        Db db = new Db(jdbcUrl, p, null, 10);
        try { db.release(db.borrow()); } catch (SQLException e) { throw new DbException(e); }
        return db;
    }

    /** Runs a SELECT and returns all rows. */
    public List<Map<String, Object>> query(String sql, Object... args) {
        return with(c -> {
            try (PreparedStatement st = prepare(c, sql, args, false); ResultSet rs = st.executeQuery()) {
                ResultSetMetaData md = rs.getMetaData();
                List<Map<String, Object>> rows = new ArrayList<>();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= md.getColumnCount(); i++) row.put(md.getColumnLabel(i), rs.getObject(i));
                    rows.add(row);
                }
                return rows;
            }
        });
    }

    /** Returns the first row, or null if there is none. */
    public Map<String, Object> queryOne(String sql, Object... args) {
        List<Map<String, Object>> rows = query(sql, args);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Returns the first column of the first row, or null. */
    public Object scalar(String sql, Object... args) {
        Map<String, Object> row = queryOne(sql, args);
        return row == null || row.isEmpty() ? null : row.values().iterator().next();
    }

    /** Runs INSERT/UPDATE/DELETE/DDL and returns the affected row count. */
    public int update(String sql, Object... args) {
        return with(c -> { try (PreparedStatement st = prepare(c, sql, args, false)) { return st.executeUpdate(); } });
    }

    /**
     * Runs an INSERT and returns the generated key (e.g. the new auto-increment id), or null if none.
     * If the driver returns several generated columns (PostgreSQL returns the whole row), the "id" column wins, else the first.
     */
    public Object insert(String sql, Object... args) {
        return with(c -> {
            try (PreparedStatement st = prepare(c, sql, args, true)) {
                st.executeUpdate();
                try (ResultSet rs = st.getGeneratedKeys()) {
                    if (rs == null || !rs.next()) return null;
                    ResultSetMetaData md = rs.getMetaData();
                    for (int i = 1; i <= md.getColumnCount(); i++) if ("id".equalsIgnoreCase(md.getColumnLabel(i))) return rs.getObject(i);
                    return rs.getObject(1);
                }
            }
        });
    }

    /** Runs work on one connection; commits if it returns, rolls back if it throws. */
    public <T> T transaction(Work<T> work) {
        if (fixed != null) {
            try { return work.run(this); } catch (RuntimeException e) { throw e; } catch (Exception e) { throw new DbException(e); }
        }
        Connection c = null;
        try {
            c = borrow();
            c.setAutoCommit(false);
            try {
                T result = work.run(new Db(url, props, c, 0));
                c.commit();
                return result;
            } catch (Throwable t) {
                try { c.rollback(); } catch (SQLException ignored) {}
                throw t;
            } finally {
                c.setAutoCommit(true);
            }
        } catch (RuntimeException | Error e) { throw e;
        } catch (Exception e) { throw new DbException(e);
        } finally { if (c != null) release(c); }
    }

    @Override
    public void close() {
        if (fixed != null) return;
        closed = true;
        Connection c;
        while ((c = idle.poll()) != null) { idleCount.decrementAndGet(); try { c.close(); } catch (SQLException ignored) {} }
    }

    /** Unchecked wrapper for SQLException and friends. */
    public static class DbException extends RuntimeException { public DbException(Throwable cause) { super(cause.getMessage(), cause); } }

    private interface SqlFn<T> { T apply(Connection c) throws SQLException; }

    private <T> T with(SqlFn<T> fn) {
        if (fixed != null) { try { return fn.apply(fixed); } catch (SQLException e) { throw new DbException(e); } }
        Connection c = null;
        try { c = borrow(); return fn.apply(c); }
        catch (SQLException e) { throw new DbException(e); }
        finally { if (c != null) release(c); }
    }

    private static PreparedStatement prepare(Connection c, String sql, Object[] args, boolean keys) throws SQLException {
        PreparedStatement st = keys ? c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS) : c.prepareStatement(sql);
        try {
            for (int i = 0; i < args.length; i++) st.setObject(i + 1, args[i]);
            return st;
        } catch (SQLException e) { st.close(); throw e; }
    }

    private Connection borrow() throws SQLException {
        if (closed) throw new SQLException("Db is closed");
        Connection c;
        while ((c = idle.poll()) != null) {
            idleCount.decrementAndGet();
            if (c.isValid(2)) return c;
            try { c.close(); } catch (SQLException ignored) {}
        }
        c = DriverManager.getConnection(url, props);
        if (url.startsWith("jdbc:sqlite:")) try (Statement st = c.createStatement()) { st.execute("PRAGMA busy_timeout = 5000"); }
        return c;
    }

    private void release(Connection c) {
        boolean reusable = false;
        try { reusable = !closed && !c.isClosed() && c.getAutoCommit(); } catch (SQLException ignored) {}
        if (reusable && idleCount.incrementAndGet() <= maxIdle) {
            idle.offer(c);
            if (closed) close(); // close() raced with us: drain again
            return;
        }
        if (reusable) idleCount.decrementAndGet();
        try { c.close(); } catch (SQLException ignored) {}
    }
}
