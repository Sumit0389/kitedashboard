package com.kitedash.risk;

import com.kitedash.auth.KiteSession;
import com.kitedash.config.AppProperties;
import com.kitedash.position.PositionService;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.utils.Constants;
import com.zerodhatech.models.BulkOrderResponse;
import com.zerodhatech.models.Order;
import com.zerodhatech.models.OrderParams;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Closes everything: cancel pending orders, buy back shorts first (frees margin), then sell longs.
 * Legs inside a group are sent in parallel on virtual threads, paced to stay under Kite's order rate limit.
 */
@Service
public class ExitService {
    private static final Logger log = LoggerFactory.getLogger(ExitService.class);

    public record Leg(String symbol, String side, int qty, String status, String orderIds, String message) {}

    public record Report(long at, double pnl, boolean dryRun, String reason, int cancelledOrders,
                         int passes, int openBefore, int stillOpen, List<Leg> legs) {}

    private final KiteSession session;
    private final PositionService positions;
    private final AppProperties props;
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private final ReentrantLock paceLock = new ReentrantLock();
    private long nextSlotNanos;

    public ExitService(KiteSession session, PositionService positions, AppProperties props) {
        this.session = session;
        this.positions = positions;
        this.props = props;
    }

    public Report exitAll(boolean dryRun, double pnl, String reason) {
        long startedAt = System.currentTimeMillis();
        List<Leg> legs = new ArrayList<>();
        int cancelled = 0;
        int passes = 0;
        int openBefore = 0;

        if (!dryRun) cancelled = cancelPendingOrders();

        int maxPasses = 1 + Math.max(0, props.risk().maxExitRetries());
        for (int pass = 1; pass <= maxPasses; pass++) {
            List<PositionService.Pos> open = positions.fetchOpenFresh();
            if (pass == 1) openBefore = open.size();
            if (!dryRun) {
                // never stack a second exit order on a symbol that already has one working
                Set<String> working = workingExitSymbols();
                open = open.stream().filter(p -> !working.contains(p.symbol())).toList();
            }
            if (open.isEmpty()) break;

            passes = pass;
            legs.addAll(placeGroup(open.stream().filter(p -> p.qty() < 0).toList(), Constants.TRANSACTION_TYPE_BUY, dryRun));
            legs.addAll(placeGroup(open.stream().filter(p -> p.qty() > 0).toList(), Constants.TRANSACTION_TYPE_SELL, dryRun));
            if (dryRun) break;
            sleep(1500); // let market orders fill before checking again
        }

        int stillOpen = dryRun ? openBefore : positions.fetchOpenFresh().size();
        Report report = new Report(startedAt, pnl, dryRun, reason, cancelled, passes, openBefore, stillOpen, List.copyOf(legs));
        log.warn("Exit finished ({}): dryRun={} openBefore={} stillOpen={} cancelled={} legs={}",
                reason, dryRun, openBefore, stillOpen, cancelled, legs.size());
        return report;
    }

    // ---------------------------------------------------------------- orders

    private List<Leg> placeGroup(List<PositionService.Pos> group, String side, boolean dryRun) {
        List<Future<Leg>> futures = new ArrayList<>();
        for (PositionService.Pos p : group) futures.add(pool.submit(() -> placeOne(p, side, dryRun)));

        List<Leg> out = new ArrayList<>();
        for (int i = 0; i < futures.size(); i++) {
            try {
                out.add(futures.get(i).get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (ExecutionException e) {
                PositionService.Pos p = group.get(i);
                out.add(new Leg(p.symbol(), side, Math.abs(p.qty()), "FAILED", "", String.valueOf(e.getCause().getMessage())));
            }
        }
        return out;
    }

    private Leg placeOne(PositionService.Pos p, String side, boolean dryRun) throws InterruptedException {
        int qty = Math.abs(p.qty());
        if (dryRun) return new Leg(p.symbol(), side, qty, "DRY_RUN", "", "Would send a MARKET " + side + " for " + qty);

        OrderParams op = new OrderParams();
        op.exchange = p.exchange();
        op.tradingsymbol = p.symbol();
        op.transactionType = side;
        op.quantity = qty;
        op.product = p.product();
        op.orderType = Constants.ORDER_TYPE_MARKET;
        op.validity = Constants.VALIDITY_DAY;
        op.tag = props.risk().tag();
        op.marketProtection = props.risk().marketProtection();

        pace();
        try {
            List<String> ids = new ArrayList<>();
            List<String> problems = new ArrayList<>();
            if (props.risk().autoSlice()) {
                List<BulkOrderResponse> responses = session.call(k -> k.placeAutoSliceOrder(op, Constants.VARIETY_REGULAR));
                for (BulkOrderResponse r : responses) {
                    if (r.orderId != null) ids.add(r.orderId);
                    if (r.bulkOrderError != null) problems.add(r.bulkOrderError.message);
                }
            } else {
                Order o = session.call(k -> k.placeOrder(op, Constants.VARIETY_REGULAR));
                if (o != null && o.orderId != null) ids.add(o.orderId);
            }
            String status = problems.isEmpty() ? "PLACED" : ids.isEmpty() ? "FAILED" : "PARTIAL";
            return new Leg(p.symbol(), side, qty, status, String.join(",", ids), String.join("; ", problems));
        } catch (RuntimeException e) {
            log.error("Exit order failed for {}: {}", p.symbol(), e.getMessage());
            return new Leg(p.symbol(), side, qty, "FAILED", "", e.getMessage());
        }
    }

    private int cancelPendingOrders() {
        List<Order> orders;
        try {
            orders = session.call(KiteConnect::getOrders);
        } catch (RuntimeException e) {
            log.error("Could not list orders to cancel: {}", e.getMessage());
            return 0;
        }
        List<Future<Boolean>> futures = new ArrayList<>();
        for (Order o : orders) {
            if (!isWorking(o)) continue;
            String variety = o.orderVariety == null || o.orderVariety.isBlank() ? Constants.VARIETY_REGULAR : o.orderVariety;
            futures.add(pool.submit(() -> {
                pace();
                try {
                    session.call(k -> k.cancelOrder(o.orderId, variety));
                    return true;
                } catch (RuntimeException e) {
                    log.warn("Could not cancel {}: {}", o.orderId, e.getMessage());
                    return false;
                }
            }));
        }
        int done = 0;
        for (Future<Boolean> f : futures) {
            try {
                if (f.get()) done++;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (ExecutionException ignored) {
                // counted as not cancelled
            }
        }
        return done;
    }

    private Set<String> workingExitSymbols() {
        try {
            List<Order> orders = session.call(KiteConnect::getOrders);
            Set<String> symbols = new HashSet<>();
            for (Order o : orders) {
                if (isWorking(o) && props.risk().tag().equals(o.tag)) symbols.add(o.tradingSymbol);
            }
            return symbols;
        } catch (RuntimeException e) {
            return Set.of();
        }
    }

    private static boolean isWorking(Order o) {
        return "OPEN".equalsIgnoreCase(o.status) || "TRIGGER PENDING".equalsIgnoreCase(o.status);
    }

    // ---------------------------------------------------------------- pacing

    /** Spaces order calls at least orderIntervalMs apart across all threads. */
    private void pace() throws InterruptedException {
        long interval = TimeUnit.MILLISECONDS.toNanos(props.risk().orderIntervalMs());
        long wait;
        paceLock.lock();
        try {
            long now = System.nanoTime();
            long slot = Math.max(now, nextSlotNanos);
            nextSlotNanos = slot + interval;
            wait = slot - now;
        } finally {
            paceLock.unlock();
        }
        if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
