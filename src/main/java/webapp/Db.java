package webapp;

import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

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
    private record Idle(Connection conn, long since) {}
    private static final long VALIDATE_AFTER_IDLE_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final long BORROW_TIMEOUT_SECONDS = 30;

    private final ConcurrentLinkedDeque<Idle> idle = new ConcurrentLinkedDeque<>();
    private final Semaphore permits;
    private final int maxConnections;
    private volatile boolean closed;

    private Db(String url, Properties props, Connection fixed, int maxConnections) {
        this.url = url; this.props = props; this.fixed = fixed; this.maxConnections = maxConnections;
        this.permits = new Semaphore(Math.max(1, maxConnections), true);
    }

    public static Db connect(String jdbcUrl) { return connect(jdbcUrl, null, null); }

    /** Opens (and tests) a connection right away so bad URLs or credentials fail fast. At most 10 connections. */
    public static Db connect(String jdbcUrl, String user, String password) { return connect(jdbcUrl, user, password, 10); }

    /**
     * Like {@link #connect(String, String, String)} with your own limit of open connections. When all are busy,
     * callers wait up to 30 s for one to become free. Keep it below the database's own limit (PostgreSQL: 100).
     */
    public static Db connect(String jdbcUrl, String user, String password, int maxConnections) {
        if (maxConnections < 1) throw new IllegalArgumentException("maxConnections must be at least 1");
        Properties p = new Properties();
        if (user != null) p.setProperty("user", user);
        if (password != null) p.setProperty("password", password);
        Db db = new Db(jdbcUrl, p, null, maxConnections);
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
                try { c.setAutoCommit(true); } catch (SQLException ignored) {} // if this fails, release() discards the connection
            }
        } catch (RuntimeException | Error e) { throw e;
        } catch (Exception e) { throw new DbException(e);
        } finally { if (c != null) release(c); }
    }

    @Override
    public void close() {
        if (fixed != null) return;
        closed = true;
        Idle i;
        while ((i = idle.pollLast()) != null) try { i.conn().close(); } catch (SQLException ignored) {}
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
        try {
            if (!permits.tryAcquire(BORROW_TIMEOUT_SECONDS, TimeUnit.SECONDS))
                throw new SQLException("Timed out after " + BORROW_TIMEOUT_SECONDS + " s waiting for a free database connection (max " + maxConnections
                    + "). Too much load, or a db call made inside transaction() on the outer Db instead of tx?");
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new SQLException("Interrupted while waiting for a connection", e); }
        try {
            Idle i;
            while ((i = idle.pollLast()) != null) { // most recently used first
                // Only check connections that sat idle for a while: a check costs a round trip on every query otherwise
                if (System.nanoTime() - i.since() < VALIDATE_AFTER_IDLE_NANOS || i.conn().isValid(2)) return i.conn();
                try { i.conn().close(); } catch (SQLException ignored) {}
            }
            Connection c = DriverManager.getConnection(url, props);
            if (url.startsWith("jdbc:sqlite:")) try (Statement st = c.createStatement()) { st.execute("PRAGMA busy_timeout = 5000"); }
            return c;
        } catch (SQLException | RuntimeException e) {
            permits.release();
            throw e;
        }
    }

    private void release(Connection c) {
        try {
            boolean reusable = false;
            try { reusable = !closed && !c.isClosed() && c.getAutoCommit(); } catch (SQLException ignored) {}
            if (reusable) {
                idle.offerLast(new Idle(c, System.nanoTime()));
                if (closed) close(); // close() raced with us: drain again
                return;
            }
            try { c.close(); } catch (SQLException ignored) {}
        } finally {
            permits.release();
        }
    }
}
