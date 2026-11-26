package com.kitedash.store;

import com.kitedash.market.Index;
import org.springframework.stereotype.Component;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Reads and writes the open-interest snapshots captured during the day. */
@Component
public class OiStore {
    /** One option contract at one moment. */
    public record Row(LocalDate expiry, double strike, boolean call, long oi, double ltp, long volume) {}

    /** Total call and put OI across a strike range at one moment. */
    public record Point(long ts, long callOi, long putOi, double spot) {}

    private final Db db;

    public OiStore(Db db) {
        this.db = db;
    }

    public void insertSnapshot(long ts, Index index, double spot, List<Row> rows) {
        db.with(c -> {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try (PreparedStatement spotStmt = c.prepareStatement("INSERT OR REPLACE INTO spot_snap (ts, idx, spot) VALUES (?,?,?)");
                 PreparedStatement ins = c.prepareStatement(
                         "INSERT OR REPLACE INTO oi_snap (ts, idx, expiry, strike, kind, oi, ltp, vol) VALUES (?,?,?,?,?,?,?,?)")) {
                spotStmt.setLong(1, ts);
                spotStmt.setString(2, index.name());
                spotStmt.setDouble(3, spot);
                spotStmt.executeUpdate();
                for (Row r : rows) {
                    ins.setLong(1, ts);
                    ins.setString(2, index.name());
                    ins.setString(3, r.expiry().toString());
                    ins.setDouble(4, r.strike());
                    ins.setString(5, r.call() ? "CE" : "PE");
                    ins.setLong(6, r.oi());
                    ins.setDouble(7, r.ltp());
                    ins.setLong(8, r.volume());
                    ins.addBatch();
                }
                ins.executeBatch();
                c.commit();
            } catch (java.sql.SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(auto);
            }
            return null;
        });
    }

    public Optional<Long> lastTs(Index index) {
        return one("SELECT MAX(ts) FROM spot_snap WHERE idx=?", index.name(), null);
    }

    public Optional<Long> firstTsFrom(Index index, long fromTs) {
        return one("SELECT MIN(ts) FROM spot_snap WHERE idx=? AND ts>=?", index.name(), fromTs);
    }

    public Optional<Long> lastTsAtOrBefore(Index index, long ts) {
        return one("SELECT MAX(ts) FROM spot_snap WHERE idx=? AND ts<=?", index.name(), ts);
    }

    public Optional<Long> lastTsBefore(Index index, long ts) {
        return one("SELECT MAX(ts) FROM spot_snap WHERE idx=? AND ts<?", index.name(), ts);
    }

    private Optional<Long> one(String sql, String idx, Long param) {
        return db.with(c -> {
            try (PreparedStatement p = c.prepareStatement(sql)) {
                p.setString(1, idx);
                if (param != null) p.setLong(2, param);
                try (ResultSet rs = p.executeQuery()) {
                    if (!rs.next()) return Optional.<Long>empty();
                    long v = rs.getLong(1);
                    return rs.wasNull() ? Optional.<Long>empty() : Optional.of(v);
                }
            }
        });
    }

    public int countSince(Index index, long fromTs) {
        return db.with(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT COUNT(*) FROM spot_snap WHERE idx=? AND ts>=?")) {
                p.setString(1, index.name());
                p.setLong(2, fromTs);
                try (ResultSet rs = p.executeQuery()) {
                    return rs.next() ? rs.getInt(1) : 0;
                }
            }
        });
    }

    public List<LocalDate> expiriesAt(Index index, long ts) {
        return db.with(c -> {
            List<LocalDate> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT DISTINCT expiry FROM oi_snap WHERE idx=? AND ts=? ORDER BY expiry")) {
                p.setString(1, index.name());
                p.setLong(2, ts);
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) out.add(LocalDate.parse(rs.getString(1)));
                }
            }
            return out;
        });
    }

    public Optional<Double> spotAt(Index index, long ts) {
        return db.with(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT spot FROM spot_snap WHERE idx=? AND ts=?")) {
                p.setString(1, index.name());
                p.setLong(2, ts);
                try (ResultSet rs = p.executeQuery()) {
                    return rs.next() ? Optional.of(rs.getDouble(1)) : Optional.<Double>empty();
                }
            }
        });
    }

    public List<Row> rowsAt(Index index, LocalDate expiry, long ts) {
        return db.with(c -> {
            List<Row> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT strike, kind, oi, ltp, vol FROM oi_snap WHERE idx=? AND expiry=? AND ts=? ORDER BY strike")) {
                p.setString(1, index.name());
                p.setString(2, expiry.toString());
                p.setLong(3, ts);
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) {
                        out.add(new Row(expiry, rs.getDouble(1), "CE".equals(rs.getString(2)), rs.getLong(3), rs.getDouble(4), rs.getLong(5)));
                    }
                }
            }
            return out;
        });
    }

    /** Total call and put OI between two strikes at every captured moment in [fromTs, toTs]. */
    public List<Point> timeline(Index index, LocalDate expiry, long fromTs, long toTs, double lowStrike, double highStrike) {
        return db.with(c -> {
            List<Point> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("""
                    SELECT o.ts,
                           COALESCE(SUM(CASE WHEN o.kind='CE' THEN o.oi END), 0),
                           COALESCE(SUM(CASE WHEN o.kind='PE' THEN o.oi END), 0),
                           s.spot
                    FROM oi_snap o JOIN spot_snap s ON s.idx=o.idx AND s.ts=o.ts
                    WHERE o.idx=? AND o.expiry=? AND o.ts BETWEEN ? AND ? AND o.strike BETWEEN ? AND ?
                    GROUP BY o.ts ORDER BY o.ts""")) {
                p.setString(1, index.name());
                p.setString(2, expiry.toString());
                p.setLong(3, fromTs);
                p.setLong(4, toTs);
                p.setDouble(5, lowStrike);
                p.setDouble(6, highStrike);
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) out.add(new Point(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getDouble(4)));
                }
            }
            return out;
        });
    }

    public void prune(long beforeTs) {
        db.with(c -> {
            try (PreparedStatement a = c.prepareStatement("DELETE FROM oi_snap WHERE ts<?");
                 PreparedStatement b = c.prepareStatement("DELETE FROM spot_snap WHERE ts<?")) {
                a.setLong(1, beforeTs);
                a.executeUpdate();
                b.setLong(1, beforeTs);
                b.executeUpdate();
            }
            return null;
        });
    }
}
