package com.kitedash.market;

import com.kitedash.auth.KiteSession;
import com.kitedash.common.Events;
import com.kitedash.common.MarketClock;
import com.zerodhatech.models.Instrument;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Downloads the NFO and BFO instrument dumps once per login and keeps only NIFTY / SENSEX options,
 * indexed as expiry -> strike -> (call, put). The dump is large, so this is done off the request path.
 */
@Service
public class InstrumentService {
    private static final Logger log = LoggerFactory.getLogger(InstrumentService.class);

    public record Leg(long token, String symbol, int lotSize) {}

    public record Strike(double price, Leg call, Leg put) {}

    /** Strikes of one expiry in ascending order, with a parallel array for binary search. */
    public static final class Book {
        private final double[] prices;
        private final Strike[] strikes;

        Book(NavigableMap<Double, Strike> map) {
            this.strikes = map.values().toArray(new Strike[0]);
            this.prices = new double[strikes.length];
            for (int i = 0; i < strikes.length; i++) prices[i] = strikes[i].price();
        }

        public int size() { return strikes.length; }

        public Strike at(int i) { return strikes[i]; }

        /** Index of the strike closest to the given spot. */
        public int nearest(double spot) {
            int i = Arrays.binarySearch(prices, spot);
            if (i >= 0) return i;
            int ins = -i - 1;
            if (ins == 0) return 0;
            if (ins == prices.length) return prices.length - 1;
            return (spot - prices[ins - 1]) <= (prices[ins] - spot) ? ins - 1 : ins;
        }
    }

    private final KiteSession session;
    private final MarketClock clock;
    private final Map<Index, NavigableMap<LocalDate, Book>> data = new ConcurrentHashMap<>();
    private volatile boolean ready;
    private volatile String error = "";

    public InstrumentService(KiteSession session, MarketClock clock) {
        this.session = session;
        this.clock = clock;
    }

    @EventListener
    public void onSessionStarted(Events.SessionStarted e) {
        ready = false;
        error = "";
        data.clear();
        Thread.startVirtualThread(this::load);
    }

    @EventListener
    public void onSessionEnded(Events.SessionEnded e) {
        ready = false;
        data.clear();
    }

    private void load() {
        long started = System.currentTimeMillis();
        try {
            // one download per exchange, shared by every index listed there
            Map<String, List<Index>> byExchange = new LinkedHashMap<>();
            for (Index index : Index.values()) byExchange.computeIfAbsent(index.optionsExchange, e -> new ArrayList<>()).add(index);
            for (Map.Entry<String, List<Index>> e : byExchange.entrySet()) {
                List<Instrument> all = session.call(k -> k.getInstruments(e.getKey()));
                for (Index index : e.getValue()) data.put(index, build(index, all));
            }
            ready = true;
            log.info("Instruments ready in {} ms", System.currentTimeMillis() - started);
        } catch (RuntimeException e) {
            error = e.getMessage();
            log.error("Could not load instruments: {}", e.getMessage());
        }
    }

    private NavigableMap<LocalDate, Book> build(Index index, List<Instrument> all) {
        LocalDate today = clock.today();
        ZoneId zone = ZoneId.systemDefault(); // the SDK parses expiry dates in the JVM zone
        Map<LocalDate, TreeMap<Double, Leg[]>> byExpiry = new TreeMap<>();

        for (Instrument i : all) {
            if (i.expiry == null || i.strike == null || !index.underlying.equals(i.name)) continue;
            boolean call = "CE".equals(i.instrument_type);
            if (!call && !"PE".equals(i.instrument_type)) continue;

            LocalDate expiry = i.expiry.toInstant().atZone(zone).toLocalDate();
            if (expiry.isBefore(today)) continue;

            double strike;
            try {
                strike = Double.parseDouble(i.strike);
            } catch (NumberFormatException e) {
                continue;
            }
            Leg[] pair = byExpiry.computeIfAbsent(expiry, d -> new TreeMap<>()).computeIfAbsent(strike, s -> new Leg[2]);
            pair[call ? 0 : 1] = new Leg(i.instrument_token, i.tradingsymbol, i.lot_size);
        }

        NavigableMap<LocalDate, Book> result = new TreeMap<>();
        byExpiry.forEach((expiry, strikes) -> {
            NavigableMap<Double, Strike> complete = new TreeMap<>();
            strikes.forEach((price, pair) -> {
                if (pair[0] != null && pair[1] != null) complete.put(price, new Strike(price, pair[0], pair[1]));
            });
            if (!complete.isEmpty()) result.put(expiry, new Book(complete));
        });
        return result;
    }

    public boolean ready()    { return ready; }
    public String error()     { return error; }

    /** Upcoming expiries, nearest first. */
    public List<LocalDate> expiries(Index index) {
        NavigableMap<LocalDate, Book> m = data.get(index);
        return m == null ? List.of() : new ArrayList<>(m.keySet());
    }

    public Optional<Book> book(Index index, LocalDate expiry) {
        NavigableMap<LocalDate, Book> m = data.get(index);
        return m == null ? Optional.empty() : Optional.ofNullable(m.get(expiry));
    }
}
