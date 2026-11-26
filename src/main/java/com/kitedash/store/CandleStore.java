package com.kitedash.store;

import com.kitedash.market.Index;
import com.kitedash.strategy.Bar;
import org.springframework.stereotype.Component;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Local cache of historical candles, so only new candles are ever downloaded. */
@Component
public class CandleStore {
    private final Db db;

    public CandleStore(Db db) {
        this.db = db;
    }

    public Optional<Long> lastTs(Index index, String timeframe) {
        return db.with(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT MAX(ts) FROM candle WHERE idx=? AND tf=?")) {
                p.setString(1, index.name());
                p.setString(2, timeframe);
                try (ResultSet rs = p.executeQuery()) {
                    if (!rs.next()) return Optional.<Long>empty();
                    long v = rs.getLong(1);
                    return rs.wasNull() ? Optional.<Long>empty() : Optional.of(v);
                }
            }
        });
    }

    public void upsert(Index index, String timeframe, List<Bar> bars) {
        if (bars.isEmpty()) return;
        db.with(c -> {
            boolean auto = c.getAutoCommit();
            c.setAutoCommit(false);
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT OR REPLACE INTO candle (idx, tf, ts, o, h, l, c, v) VALUES (?,?,?,?,?,?,?,?)")) {
                for (Bar b : bars) {
                    p.setString(1, index.name());
                    p.setString(2, timeframe);
                    p.setLong(3, b.ts());
                    p.setDouble(4, b.open());
                    p.setDouble(5, b.high());
                    p.setDouble(6, b.low());
                    p.setDouble(7, b.close());
                    p.setLong(8, b.volume());
                    p.addBatch();
                }
                p.executeBatch();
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

    public List<Bar> load(Index index, String timeframe, long fromTs) {
        return db.with(c -> {
            List<Bar> out = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT ts, o, h, l, c, v FROM candle WHERE idx=? AND tf=? AND ts>=? ORDER BY ts")) {
                p.setString(1, index.name());
                p.setString(2, timeframe);
                p.setLong(3, fromTs);
                try (ResultSet rs = p.executeQuery()) {
                    while (rs.next()) out.add(new Bar(rs.getLong(1), rs.getDouble(2), rs.getDouble(3), rs.getDouble(4), rs.getDouble(5), rs.getLong(6)));
                }
            }
            return out;
        });
    }
}
