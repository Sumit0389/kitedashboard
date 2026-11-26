package com.kitedash.capture;

import com.kitedash.auth.KiteSession;
import com.kitedash.common.Errors;
import com.kitedash.common.MarketClock;
import com.kitedash.config.AppProperties;
import com.kitedash.market.Index;
import com.kitedash.market.InstrumentService;
import com.kitedash.store.OiStore;
import com.zerodhatech.models.LTPQuote;
import com.zerodhatech.models.Quote;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Quietly records option open interest during market hours so it can be analysed later.
 * Cost: one LTP call and a few quote calls per index every few minutes, no WebSocket, no background computation.
 * The same method also serves the on-demand analysis, which takes one fresh snapshot before it starts.
 */
@Service
public class OiCaptureService {
    private static final Logger log = LoggerFactory.getLogger(OiCaptureService.class);
    private static final int QUOTE_BATCH = 400;          // Kite allows up to 500 instruments per call
    private static final long QUOTE_GAP_MS = 1100;       // Kite allows 1 quote call per second
    private static final LocalTime CLOSING_FROM = LocalTime.of(15, 29);

    public record Status(boolean enabled, int intervalMinutes, List<String> indices, long lastCaptureAt, String lastError) {}

    private final KiteSession session;
    private final InstrumentService instruments;
    private final OiStore store;
    private final MarketClock clock;
    private final AppProperties props;

    private final ReentrantLock lock = new ReentrantLock();
    private long lastQuoteAt;
    private volatile long lastSlotKey = -1;
    private volatile LocalDate closingDone;
    private volatile LocalDate prunedOn;
    private volatile long lastCaptureAt;
    private volatile String lastError = "";

    public OiCaptureService(KiteSession session, InstrumentService instruments, OiStore store, MarketClock clock, AppProperties props) {
        this.session = session;
        this.instruments = instruments;
        this.store = store;
        this.clock = clock;
        this.props = props;
    }

    public List<Index> configuredIndices() {
        List<Index> out = new ArrayList<>();
        for (String name : props.capture().indices()) {
            try {
                out.add(Index.parse(name));
            } catch (Errors.BadRequest e) {
                log.warn("Ignoring unknown capture index '{}'", name);
            }
        }
        return out;
    }

    public Status status() {
        return new Status(props.capture().enabled(), props.capture().intervalMinutes(),
                configuredIndices().stream().map(Enum::name).toList(), lastCaptureAt, lastError);
    }

    // ---------------------------------------------------------------- scheduled capture

    @Scheduled(fixedDelay = 20_000)
    void poll() {
        if (!props.capture().enabled() || !session.isActive() || !instruments.ready()) return;

        ZonedDateTime now = clock.now();
        LocalDate today = now.toLocalDate();
        boolean closing = !today.equals(closingDone) && !now.toLocalTime().isBefore(CLOSING_FROM) && now.toLocalTime().isBefore(LocalTime.of(15, 30))
                && clock.isOpen();
        if (!clock.isOpen()) return;

        int interval = Math.max(1, props.capture().intervalMinutes());
        long slot = today.toEpochDay() * 10_000L + (now.getHour() * 60 + now.getMinute()) / interval;
        if (slot == lastSlotKey && !closing) return;

        lastSlotKey = slot;
        if (closing) closingDone = today;
        captureAll();

        if (!today.equals(prunedOn)) {
            prunedOn = today;
            try {
                store.prune(System.currentTimeMillis() - props.capture().retentionDays() * 86_400_000L);
            } catch (RuntimeException e) {
                log.warn("Prune failed: {}", e.getMessage());
            }
        }
    }

    private void captureAll() {
        for (Index index : configuredIndices()) {
            try {
                captureNow(index);
                lastError = "";
            } catch (RuntimeException e) {
                lastError = index + ": " + e.getMessage();
                log.warn("Capture failed for {}: {}", index, e.getMessage());
            }
        }
    }

    // ---------------------------------------------------------------- one snapshot

    /** Takes and stores one snapshot of an index's option chain. Returns the timestamp it was stored under. */
    public long captureNow(Index index) {
        lock.lock();
        try {
            if (!instruments.ready()) throw new Errors.Conflict("Instruments are still loading. Try again in a few seconds.");
            long ts = System.currentTimeMillis();

            double spot = fetchSpot(index);
            double pct = props.capture().rangePercent() / 100.0;
            double low = spot * (1 - pct), high = spot * (1 + pct);

            // which contracts to ask for, remembered so the answers can be matched back
            record Meta(LocalDate expiry, double strike, boolean call) {}
            Map<String, Meta> wanted = new LinkedHashMap<>();
            List<LocalDate> expiries = instruments.expiries(index).stream().limit(Math.max(1, props.capture().expiries())).toList();
            for (LocalDate expiry : expiries) {
                instruments.book(index, expiry).ifPresent(book -> {
                    for (int i = 0; i < book.size(); i++) {
                        InstrumentService.Strike s = book.at(i);
                        if (s.price() < low || s.price() > high) continue;
                        wanted.put(index.optionsExchange + ":" + s.call().symbol(), new Meta(expiry, s.price(), true));
                        wanted.put(index.optionsExchange + ":" + s.put().symbol(), new Meta(expiry, s.price(), false));
                    }
                });
            }
            if (wanted.isEmpty()) throw new Errors.Conflict("No option contracts found for " + index + ".");

            List<OiStore.Row> rows = new ArrayList<>(wanted.size());
            List<String> keys = new ArrayList<>(wanted.keySet());
            for (int from = 0; from < keys.size(); from += QUOTE_BATCH) {
                String[] batch = keys.subList(from, Math.min(keys.size(), from + QUOTE_BATCH)).toArray(new String[0]);
                paceQuotes();
                Map<String, Quote> quotes = session.call(k -> k.getQuote(batch));
                for (Map.Entry<String, Quote> e : quotes.entrySet()) {
                    Meta m = wanted.get(e.getKey());
                    Quote q = e.getValue();
                    if (m == null || q == null) continue;
                    rows.add(new OiStore.Row(m.expiry(), m.strike(), m.call(), Math.round(q.oi), q.lastPrice, Math.round(q.volumeTradedToday)));
                }
            }
            store.insertSnapshot(ts, index, spot, rows);
            lastCaptureAt = ts;
            log.debug("Captured {} rows for {}", rows.size(), index);
            return ts;
        } finally {
            lock.unlock();
        }
    }

    private double fetchSpot(Index index) {
        paceQuotes();
        Map<String, LTPQuote> ltp = session.call(k -> k.getLTP(new String[]{index.spotKey()}));
        LTPQuote q = ltp.get(index.spotKey());
        if (q == null || q.lastPrice <= 0) throw new Errors.Conflict("No spot price for " + index + " yet.");
        return q.lastPrice;
    }

    /** Keeps at least a second between quote-type calls. Called with the lock held. */
    private void paceQuotes() {
        long wait = QUOTE_GAP_MS - (System.currentTimeMillis() - lastQuoteAt);
        if (wait > 0) {
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        lastQuoteAt = System.currentTimeMillis();
    }
}
