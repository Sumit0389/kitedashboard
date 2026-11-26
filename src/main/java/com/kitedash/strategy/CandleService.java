package com.kitedash.strategy;

import com.kitedash.auth.KiteSession;
import com.kitedash.common.Errors;
import com.kitedash.common.MarketClock;
import com.kitedash.config.AppConfig;
import com.kitedash.config.AppProperties;
import com.kitedash.market.Index;
import com.kitedash.store.CandleStore;
import com.zerodhatech.models.HistoricalData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Optional;

/**
 * Historical candles for the strategy analysis. Everything downloaded is cached in SQLite, so after the first run
 * only the newest few days are fetched.
 */
@Service
public class CandleService {
    private static final Logger log = LoggerFactory.getLogger(CandleService.class);
    private static final DateTimeFormatter KITE_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ");
    private static final LocalTime CLOSE = LocalTime.of(15, 30);

    public record Loaded(Bar[] bars, String note) {}

    private final KiteSession session;
    private final CandleStore store;
    private final MarketClock clock;
    private final AppProperties props;

    public CandleService(KiteSession session, CandleStore store, MarketClock clock, AppProperties props) {
        this.session = session;
        this.store = store;
        this.clock = clock;
        this.props = props;
    }

    /** @param timeframe DAY or HOUR */
    public Loaded load(Index index, String timeframe, int years) {
        boolean day = "DAY".equals(timeframe);
        LocalDate today = clock.today();
        LocalDate wantFrom = today.minusYears(years);
        Optional<Long> last = store.lastTs(index, timeframe);
        String note = "";

        if (session.isActive()) {
            LocalDate from = last.map(ts -> dateOf(ts).minusDays(3)).orElse(wantFrom);
            if (from.isBefore(wantFrom)) from = wantFrom;
            try {
                download(index, timeframe, from, today, day);
            } catch (RuntimeException e) {
                if (last.isEmpty()) throw e;
                note = "New candles could not be downloaded (" + e.getMessage() + "), so cached history was used.";
            }
        } else if (last.isEmpty()) {
            throw new Errors.NotLoggedIn();
        } else {
            note = "You are not signed in, so cached history was used.";
        }

        long fromMillis = wantFrom.atStartOfDay(AppConfig.IST).toInstant().toEpochMilli();
        List<Bar> all = store.load(index, timeframe, fromMillis);
        long now = System.currentTimeMillis();
        while (!all.isEmpty() && !complete(all.get(all.size() - 1), day, now)) all.remove(all.size() - 1);
        return new Loaded(all.toArray(new Bar[0]), note);
    }

    private void download(Index index, String timeframe, LocalDate from, LocalDate to, boolean day) {
        String interval = day ? "day" : "60minute";
        int chunkDays = day ? 1500 : 360;      // Kite allows 2000 days of daily and 400 days of hourly per request
        String token = Long.toString(index.spotToken(props.market()));

        LocalDate start = from;
        int calls = 0;
        while (!start.isAfter(to)) {
            LocalDate end = start.plusDays(chunkDays);
            if (end.isAfter(to)) end = to;
            Date fromDate = toDate(start.atStartOfDay());
            Date toDate = toDate(end.atTime(23, 59, 59));
            HistoricalData data = session.call(k -> k.getHistoricalData(fromDate, toDate, token, interval, false, false));
            List<Bar> bars = new ArrayList<>(data.dataArrayList.size());
            for (HistoricalData h : data.dataArrayList) {
                long ts = OffsetDateTime.parse(h.timeStamp, KITE_TS).toInstant().toEpochMilli();
                bars.add(new Bar(ts, h.open, h.high, h.low, h.close, h.volume));
            }
            store.upsert(index, timeframe, bars);
            calls++;
            start = end.plusDays(1);
            if (!start.isAfter(to)) pause(400);   // Kite allows about 3 historical calls per second
        }
        log.info("Downloaded {} {} candles for {} in {} call(s)", timeframe, interval, index, calls);
    }

    /** A candle still being formed would make today's signal unreliable, so it is left out. */
    private boolean complete(Bar bar, boolean day, long now) {
        if (day) {
            LocalDate d = dateOf(bar.ts());
            return !(d.equals(clock.today()) && clock.isOpen());
        }
        long closeOfDay = dateOf(bar.ts()).atTime(CLOSE).atZone(AppConfig.IST).toInstant().toEpochMilli();
        return now >= Math.min(bar.ts() + 3_600_000L, closeOfDay);
    }

    private static LocalDate dateOf(long ts) {
        return Instant.ofEpochMilli(ts).atZone(AppConfig.IST).toLocalDate();
    }

    /** Kite formats these dates in the JVM's zone, so build the Date so that it prints as the intended India time. */
    private static Date toDate(LocalDateTime indiaTime) {
        return Date.from(indiaTime.atZone(ZoneId.systemDefault()).toInstant());
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
