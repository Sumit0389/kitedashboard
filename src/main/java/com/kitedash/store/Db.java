package com.kitedash.store;

import com.kitedash.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One SQLite file, one connection, one lock. SQLite allows a single writer anyway, and the load here is tiny.
 * The connection is opened on first use, so a database problem can only ever affect the analysis features,
 * never the loss guard.
 */
@Component
public class Db implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(Db.class);

    @FunctionalInterface
    public interface Work<T> {
        T run(Connection c) throws SQLException;
    }

    public static class DbException extends RuntimeException {
        public DbException(String message, Throwable cause) { super(message, cause); }
    }

    private final Path file;
    private final ReentrantLock lock = new ReentrantLock();
    private Connection conn; // guarded by lock

    public Db(AppProperties props) {
        this.file = Path.of(props.dataDir()).resolve("kitedash.db");
    }

    public <T> T with(Work<T> work) {
        lock.lock();
        try {
            return work.run(connection());
        } catch (SQLException e) {
            throw new DbException("Database error: " + e.getMessage(), e);
        } finally {
            lock.unlock();
        }
    }

    private Connection connection() throws SQLException {
        if (conn != null && !conn.isClosed()) return conn;
        try {
            Files.createDirectories(file.getParent());
        } catch (IOException e) {
            throw new SQLException("Cannot create " + file.getParent() + ": " + e.getMessage(), e);
        }
        Connection c = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath());
        try (Statement s = c.createStatement()) {
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("PRAGMA synchronous=NORMAL");
            s.execute("PRAGMA busy_timeout=5000");
            s.execute("""
                    CREATE TABLE IF NOT EXISTS oi_snap (
                      ts INTEGER NOT NULL, idx TEXT NOT NULL, expiry TEXT NOT NULL,
                      strike REAL NOT NULL, kind TEXT NOT NULL,
                      oi INTEGER NOT NULL, ltp REAL NOT NULL, vol INTEGER NOT NULL,
                      PRIMARY KEY (idx, expiry, ts, strike, kind)
                    ) WITHOUT ROWID""");
            s.execute("CREATE INDEX IF NOT EXISTS oi_snap_ts ON oi_snap (idx, ts)");
            s.execute("""
                    CREATE TABLE IF NOT EXISTS spot_snap (
                      ts INTEGER NOT NULL, idx TEXT NOT NULL, spot REAL NOT NULL,
                      PRIMARY KEY (idx, ts)
                    ) WITHOUT ROWID""");
            s.execute("DROP TABLE IF EXISTS candle"); // cache of the removed strategy analysis
            s.execute("""
                    CREATE TABLE IF NOT EXISTS mock_order (
                      id INTEGER PRIMARY KEY AUTOINCREMENT,
                      ts INTEGER NOT NULL, token INTEGER NOT NULL, exchange TEXT NOT NULL, symbol TEXT NOT NULL,
                      product TEXT NOT NULL, side TEXT NOT NULL, qty INTEGER NOT NULL, price REAL NOT NULL,
                      status TEXT NOT NULL, source TEXT NOT NULL, note TEXT NOT NULL
                    )""");
        }
        log.info("Database ready at {}", file.toAbsolutePath());
        conn = c;
        return c;
    }

    @Override
    public void close() {
        lock.lock();
        try {
            if (conn != null) conn.close();
        } catch (SQLException e) {
            log.debug("Closing database: {}", e.getMessage());
        } finally {
            lock.unlock();
        }
    }
}
