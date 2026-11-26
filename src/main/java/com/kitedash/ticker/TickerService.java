package com.kitedash.ticker;

import com.kitedash.auth.KiteSession;
import com.kitedash.common.Events;
import com.kitedash.config.AppProperties;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.models.Tick;
import com.zerodhatech.ticker.KiteTicker;
import com.zerodhatech.ticker.OnError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * One WebSocket connection, one in-memory quote cache.
 * Everything else (risk engine, positions, option chain) reads from the cache, so the hot path never touches the network.
 * Consumers declare what they need with {@link #setSubscription}; this class reconciles that with the socket.
 */
@Service
public class TickerService {
    private static final Logger log = LoggerFactory.getLogger(TickerService.class);

    /** Latest tick for one instrument. close, oi and volume are only populated in quote/full mode. */
    public record Quote(double ltp, double close, double oi, long volume, long receivedAt) {
        public double changePct() {
            return close > 0 ? (ltp - close) / close * 100.0 : Double.NaN;
        }
    }

    private record Owner(Set<Long> tokens, boolean full) {}

    private final KiteSession session;
    private final AppProperties props;
    private final ApplicationEventPublisher events;

    private final ConcurrentHashMap<Long, Quote> quotes = new ConcurrentHashMap<>();
    private final List<Runnable> tickListeners = new CopyOnWriteArrayList<>();

    // guarded by "this"
    private final Map<String, Owner> owners = new LinkedHashMap<>();
    private final Set<Long> subscribed = new HashSet<>();
    private final Map<Long, String> modes = new HashMap<>();

    private volatile KiteTicker ticker;
    private volatile boolean connected;
    private volatile long lastTickAt;

    public TickerService(KiteSession session, AppProperties props, ApplicationEventPublisher events) {
        this.session = session;
        this.props = props;
        this.events = events;
    }

    // ---------------------------------------------------------------- lifecycle

    @EventListener
    public void onSessionStarted(Events.SessionStarted e) {
        start();
    }

    @EventListener
    public void onSessionEnded(Events.SessionEnded e) {
        stop();
    }

    private synchronized void start() {
        stop();
        KiteTicker t = new KiteTicker(session.accessToken(), session.apiKey());
        t.setTryReconnection(true);
        try {
            t.setMaximumRetries(50);
            t.setMaximumRetryInterval(10); // seconds, the SDK minimum is 5
        } catch (KiteException e) {
            log.warn("Could not configure ticker retries: {}", e.message);
        }

        t.setOnConnectedListener(() -> {
            connected = true;
            log.info("Ticker connected");
            synchronized (this) {
                subscribed.clear();   // after a reconnect the server has forgotten everything
                modes.clear();
                reconcile();
            }
        });
        t.setOnDisconnectedListener(() -> {
            connected = false;
            log.warn("Ticker disconnected");
        });
        t.setOnErrorListener(new OnError() {
            @Override public void onError(Exception e)       { log.warn("Ticker error: {}", e.getMessage()); }
            @Override public void onError(KiteException e)   { log.warn("Ticker error: {}", e.message); }
            @Override public void onError(String error)      { log.warn("Ticker error: {}", error); }
        });
        t.setOnTickerArrivalListener(this::handleTicks);
        t.setOnOrderUpdateListener(o -> events.publishEvent(new Events.OrderUpdated(o.orderId, o.status)));

        ticker = t;
        // the two index tokens drive the option-chain ATM strike
        owners.put("index", new Owner(Set.of(props.market().niftyToken(), props.market().sensexToken()), false));
        Thread.startVirtualThread(t::connect);
    }

    private synchronized void stop() {
        KiteTicker t = ticker;
        ticker = null;
        connected = false;
        owners.clear();
        subscribed.clear();
        modes.clear();
        quotes.clear();
        if (t != null) {
            try {
                t.disconnect();
            } catch (RuntimeException e) {
                log.debug("Ticker disconnect: {}", e.getMessage());
            }
        }
    }

    // ---------------------------------------------------------------- subscriptions

    /** Replaces everything this owner wants. Tokens wanted by several owners are subscribed once, in the richest mode. */
    public synchronized void setSubscription(String owner, Set<Long> tokens, boolean fullMode) {
        if (tokens.isEmpty()) owners.remove(owner);
        else owners.put(owner, new Owner(Set.copyOf(tokens), fullMode));
        reconcile();
    }

    private void reconcile() {
        KiteTicker t = ticker;
        if (t == null || !connected) return;

        Map<Long, String> want = new HashMap<>();
        for (Owner o : owners.values()) {
            String mode = o.full() ? KiteTicker.modeFull : KiteTicker.modeLTP;
            for (long token : o.tokens()) {
                want.merge(token, mode, (a, b) -> KiteTicker.modeFull.equals(a) || KiteTicker.modeFull.equals(b) ? KiteTicker.modeFull : a);
            }
        }

        ArrayList<Long> remove = new ArrayList<>();
        for (long token : subscribed) if (!want.containsKey(token)) remove.add(token);
        if (!remove.isEmpty()) {
            t.unsubscribe(remove);
            subscribed.removeAll(remove);
            remove.forEach(modes::remove);
        }

        ArrayList<Long> add = new ArrayList<>();
        for (long token : want.keySet()) if (!subscribed.contains(token)) add.add(token);
        if (!add.isEmpty()) {
            t.subscribe(add);       // the SDK subscribes in "quote" mode, modes are fixed up below
            subscribed.addAll(add);
        }

        ArrayList<Long> full = new ArrayList<>();
        ArrayList<Long> ltp = new ArrayList<>();
        for (Map.Entry<Long, String> e : want.entrySet()) {
            if (e.getValue().equals(modes.get(e.getKey()))) continue;
            (KiteTicker.modeFull.equals(e.getValue()) ? full : ltp).add(e.getKey());
        }
        if (!full.isEmpty()) t.setMode(full, KiteTicker.modeFull);
        if (!ltp.isEmpty()) t.setMode(ltp, KiteTicker.modeLTP);
        modes.putAll(want);
    }

    // ---------------------------------------------------------------- ticks

    private void handleTicks(ArrayList<Tick> ticks) {
        long now = System.currentTimeMillis();
        for (Tick t : ticks) {
            quotes.put(t.getInstrumentToken(),
                    new Quote(t.getLastTradedPrice(), t.getClosePrice(), t.getOi(), t.getVolumeTradedToday(), now));
        }
        lastTickAt = now;
        for (Runnable r : tickListeners) {
            try {
                r.run();
            } catch (RuntimeException e) {
                log.error("Tick listener failed", e);
            }
        }
    }

    /** Runs on the ticker thread after every batch of ticks, so keep it cheap. */
    public void addTickListener(Runnable listener) {
        tickListeners.add(listener);
    }

    // ---------------------------------------------------------------- reads

    public Optional<Quote> quote(long token) {
        return Optional.ofNullable(quotes.get(token));
    }

    /** Last traded price, or NaN if nothing has arrived yet. */
    public double ltp(long token) {
        Quote q = quotes.get(token);
        return q == null ? Double.NaN : q.ltp();
    }

    /** Last traded price only if the tick is newer than maxAgeMs, otherwise NaN. */
    public double freshLtp(long token, long maxAgeMs) {
        Quote q = quotes.get(token);
        if (q == null || System.currentTimeMillis() - q.receivedAt() > maxAgeMs) return Double.NaN;
        return q.ltp();
    }

    public boolean isConnected() {
        return connected;
    }

    public long lastTickAgeMs() {
        return lastTickAt == 0 ? -1 : System.currentTimeMillis() - lastTickAt;
    }
}
