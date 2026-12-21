package webapp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DbTest {
    @Test void crudAndTransactions(@TempDir Path dir) throws Exception {
        try (Db db = Db.connect("jdbc:sqlite:" + dir.resolve("t.db"))) {
            db.update("CREATE TABLE t (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT NOT NULL)");
            assertEquals(1, ((Number) db.insert("INSERT INTO t (name) VALUES (?)", "a")).intValue());
            assertEquals(2, ((Number) db.insert("INSERT INTO t (name) VALUES (?)", "b")).intValue());
            assertEquals(Map.of("id", 2, "name", "b"), db.queryOne("SELECT * FROM t WHERE id = ?", 2));
            assertNull(db.queryOne("SELECT * FROM t WHERE id = ?", 99));
            assertThrows(RuntimeException.class, () -> db.transaction(tx -> { tx.insert("INSERT INTO t (name) VALUES (?)", "x"); throw new RuntimeException("boom"); }));
            assertEquals(2, ((Number) db.scalar("SELECT COUNT(*) FROM t")).intValue(), "rolled back");
            db.transaction(tx -> tx.update("UPDATE t SET name = ? WHERE id = 1", "z"));
            assertEquals("z", db.scalar("SELECT name FROM t WHERE id = 1"));
            assertThrows(Db.DbException.class, () -> db.query("SELECT * FROM nope"));
        }
    }

    @Test void poolNeverExceedsMaxConnections(@TempDir Path dir) throws Exception {
        AtomicInteger inUse = new AtomicInteger(), peak = new AtomicInteger();
        try (Db db = Db.connect("jdbc:sqlite:" + dir.resolve("p.db"), null, null, 3)) {
            db.update("CREATE TABLE t (n INTEGER)");
            ExecutorService ex = Executors.newFixedThreadPool(20);
            List<Future<?>> fs = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                int n = i;
                fs.add(ex.submit(() -> db.transaction(tx -> {
                    peak.accumulateAndGet(inUse.incrementAndGet(), Math::max);
                    tx.update("INSERT INTO t VALUES (?)", n);
                    Thread.sleep(2);
                    inUse.decrementAndGet();
                    return null;
                })));
            }
            for (Future<?> f : fs) f.get(30, TimeUnit.SECONDS);
            ex.shutdown();
            assertEquals(100, ((Number) db.scalar("SELECT COUNT(*) FROM t")).intValue());
            assertTrue(peak.get() <= 3, "peak " + peak.get());
        }
    }
}
