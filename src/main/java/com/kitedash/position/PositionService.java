package com.kitedash.position;

import com.kitedash.auth.KiteSession;
import com.kitedash.common.Events;
import com.kitedash.common.Num;
import com.kitedash.config.AppProperties;
import com.kitedash.ticker.TickerService;
import com.zerodhatech.models.Position;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Keeps a snapshot of net positions from the REST API and prices it with live ticks.
 * The snapshot is refreshed every few seconds and immediately after any order update;
 * between refreshes only the prices change, which is a cheap in-memory calculation.
 */
@Service
public class PositionService implements PositionBook {
    private static final Logger log = LoggerFactory.getLogger(PositionService.class);

    /** One net position as last reported by Kite. */
    public record Pos(long token, String symbol, String exchange, String product, int qty,
                      double buyValue, double sellValue, double multiplier, double lastPrice, double avg, double apiPnl, double realised) {
        public boolean open() { return qty != 0; }
        public String key() { return PositionBook.key(symbol, product); }
    }

    /** A position priced with the newest available LTP. key identifies it for the selected-positions limit. */
    public record Row(String key, long token, String symbol, String exchange, String product, int qty, double avg, Double ltp, double pnl) {}

    /** Allocation-free summary used on the hot path (every tick batch). */
    public record Totals(double pnl, int openCount) {}

    /** totalPnl = bookedPnl (closed trades today) + openPnl (what the open positions are showing right now). */
    public record Live(List<Row> rows, double totalPnl, double bookedPnl, double openPnl, int openCount, long snapshotAgeMs, String error) {
        static Live empty() { return new Live(List.of(), 0.0, 0.0, 0.0, 0, -1, ""); }
    }

    private final KiteSession session;
    private final TickerService ticker;
    private final AppProperties props;
    private final ApplicationEventPublisher events;

    private final ReentrantLock refreshLock = new ReentrantLock();
    private final AtomicBoolean debouncing = new AtomicBoolean();
    private volatile List<Pos> snapshot = List.of();
    private volatile long snapshotAt;
    private volatile String error = "";

    public PositionService(KiteSession session, TickerService ticker, AppProperties props, ApplicationEventPublisher events) {
        this.session = session;
        this.ticker = ticker;
        this.props = props;
        this.events = events;
    }

    // ---------------------------------------------------------------- refresh

    @EventListener
    public void onSessionStarted(Events.SessionStarted e) {
        snapshot = List.of();
        error = "";
        Thread.startVirtualThread(() -> safeRefresh());
    }

    @EventListener
    public void onSessionEnded(Events.SessionEnded e) {
        snapshot = List.of();
    }

    /** An order changed state, so positions probably changed too. Debounced so a burst of updates costs one call. */
    @EventListener
    public void onOrderUpdated(Events.OrderUpdated e) {
        if (!debouncing.compareAndSet(false, true)) return;
        Thread.startVirtualThread(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } finally {
                debouncing.set(false);
            }
            safeRefresh();
        });
    }

    @Scheduled(fixedDelayString = "${app.risk.positions-refresh-ms}")
    void poll() {
        if (session.isActive()) safeRefresh();
    }

    private void safeRefresh() {
        try {
            if (refreshLock.tryLock()) {
                try {
                    refreshNow();
                } finally {
                    refreshLock.unlock();
                }
            }
        } catch (RuntimeException e) {
            error = e.getMessage();
            log.warn("Position refresh failed: {}", e.getMessage());
        }
    }

    /** Blocking refresh used by the exit executor, which must never act on stale data. */
    @Override
    public List<Pos> fetchOpenFresh() {
        refreshLock.lock();
        try {
            refreshNow();
        } finally {
            refreshLock.unlock();
        }
        return snapshot.stream().filter(Pos::open).toList();
    }

    private void refreshNow() {
        Map<String, List<Position>> all = session.call(k -> k.getPositions());
        List<Position> net = all.get("net");
        List<Pos> fresh = new ArrayList<>();
        if (net != null) {
            for (Position p : net) {
                long token;
                try {
                    token = Long.parseLong(p.instrumentToken);
                } catch (RuntimeException e) {
                    continue;
                }
                double avg = p.netQuantity > 0 ? Num.nz(p.buyPrice) : p.netQuantity < 0 ? Num.nz(p.sellPrice) : 0.0;
                fresh.add(new Pos(token, p.tradingSymbol, p.exchange, p.product, p.netQuantity,
                        Num.nz(p.buyValue), Num.nz(p.sellValue), p.multiplier == null ? 1.0 : p.multiplier,
                        Num.nz(p.lastPrice), avg, Num.nz(p.pnl), Num.nz(p.realised)));
            }
        }
        snapshot = List.copyOf(fresh);
        snapshotAt = System.currentTimeMillis();
        error = "";

        Set<Long> openTokens = new HashSet<>();
        for (Pos p : fresh) if (p.open()) openTokens.add(p.token());
        ticker.setSubscription("positions", openTokens, false);

        events.publishEvent(new Events.PositionsRefreshed());
    }

    // ---------------------------------------------------------------- live view

    /** Total P&L and open-position count without building rows. Safe to call thousands of times a second. */
    @Override
    public Totals totals() {
        return totals(null);
    }

    /** @param keys only these positions, or null for all of them */
    @Override
    public Totals totals(Set<String> keys) {
        double total = 0.0;
        int open = 0;
        for (Pos p : snapshot) {
            if (keys != null && !keys.contains(p.key())) continue;
            double ltp = 0.0;
            if (p.open()) {
                open++;
                ltp = ticker.freshLtp(p.token(), props.risk().staleTickMs());
                if (Double.isNaN(ltp)) ltp = p.lastPrice();
            }
            total += PnlMath.pnl(p.sellValue(), p.buyValue(), p.qty(), ltp, p.multiplier());
        }
        return new Totals(total, open);
    }

    /** Prices the snapshot with the newest ticks. Falls back to Kite's own last price when a tick is stale. */
    @Override
    public Live live() {
        List<Pos> ps = snapshot;
        if (ps.isEmpty()) return new Live(List.of(), 0.0, 0.0, 0.0, 0, snapshotAt == 0 ? -1 : System.currentTimeMillis() - snapshotAt, error);

        List<Row> rows = new ArrayList<>(ps.size());
        double total = 0.0, booked = 0.0;
        int open = 0;
        for (Pos p : ps) {
            booked += p.realised();
            double ltp = Double.NaN;
            if (p.open()) {
                open++;
                ltp = ticker.freshLtp(p.token(), props.risk().staleTickMs());
                if (Double.isNaN(ltp)) ltp = p.lastPrice();
            }
            double pnl = PnlMath.pnl(p.sellValue(), p.buyValue(), p.qty(), p.open() ? ltp : 0.0, p.multiplier());
            total += pnl;
            rows.add(new Row(p.key(), p.token(), p.symbol(), p.exchange(), p.product(), p.qty(), p.avg(), Num.json(ltp), pnl));
        }
        rows.sort(Comparator.comparing((Row r) -> r.qty() == 0).thenComparing(Row::symbol));
        return new Live(rows, total, booked, total - booked, open, System.currentTimeMillis() - snapshotAt, error);
    }

    public Live emptyView() {
        return Live.empty();
    }
}
