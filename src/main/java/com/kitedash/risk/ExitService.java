package com.kitedash.risk;

import com.kitedash.auth.KiteSession;
import com.kitedash.broker.KiteOrders;
import com.kitedash.broker.Leg;
import com.kitedash.broker.MockBroker;
import com.kitedash.broker.OrderRouter;
import com.kitedash.broker.OrderSpec;
import com.kitedash.config.AppProperties;
import com.kitedash.position.PositionBook;
import com.kitedash.position.PositionService;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.utils.Constants;
import com.zerodhatech.models.Order;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Closes positions: cancel pending orders, buy back shorts first (frees margin), then sell longs.
 * It closes every position, or only the ones whose keys are given (the selected-positions limit).
 * In dry run the positions and the closing orders are those of the mock account; nothing reaches Zerodha.
 * Exits never overlap: a second one waits for the first and then finds less (or nothing) to close.
 */
@Service
public class ExitService {
    private static final Logger log = LoggerFactory.getLogger(ExitService.class);

    /** scope: "ALL" or "SELECTED". */
    public record Report(long at, double pnl, boolean dryRun, String reason, String scope, int cancelledOrders,
                         int passes, int openBefore, int stillOpen, List<Leg> legs) {}

    private final KiteSession session;
    private final PositionService positions;
    private final MockBroker mock;
    private final OrderRouter router;
    private final KiteOrders kite;
    private final AppProperties props;
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private final ReentrantLock exitLock = new ReentrantLock();

    public ExitService(KiteSession session, PositionService positions, MockBroker mock, OrderRouter router,
                       KiteOrders kite, AppProperties props) {
        this.session = session;
        this.positions = positions;
        this.mock = mock;
        this.router = router;
        this.kite = kite;
        this.props = props;
    }

    /** @param keys the positions to close, or null for every position */
    public Report exit(boolean dryRun, Set<String> keys, double pnl, String reason) {
        exitLock.lock();
        try {
            return run(dryRun, keys, pnl, reason);
        } finally {
            exitLock.unlock();
        }
    }

    private Report run(boolean dryRun, Set<String> keys, double pnl, String reason) {
        long startedAt = System.currentTimeMillis();
        PositionBook book = dryRun ? mock : positions;
        String scope = keys == null ? "ALL" : "SELECTED";
        String source = reason + (keys == null ? "" : " (selected)");
        List<Leg> legs = new ArrayList<>();
        int cancelled = 0;
        int passes = 0;
        int openBefore = 0;

        if (!dryRun) cancelled = cancelPendingOrders(keys == null ? null : symbolsOf(keys));

        int maxPasses = dryRun ? 1 : 1 + Math.max(0, props.risk().maxExitRetries());
        for (int pass = 1; pass <= maxPasses; pass++) {
            List<PositionService.Pos> open = filter(book.fetchOpenFresh(), keys);
            if (pass == 1) openBefore = open.size();
            if (!dryRun) {
                // never stack a second exit order on a symbol that already has one working
                Set<String> working = workingExitSymbols();
                open = open.stream().filter(p -> !working.contains(p.symbol())).toList();
            }
            if (open.isEmpty()) break;

            passes = pass;
            legs.addAll(router.parallel(specs(open, true), dryRun, props.risk().tag(), source));
            legs.addAll(router.parallel(specs(open, false), dryRun, props.risk().tag(), source));
            if (dryRun) break;
            sleep(1500); // let market orders fill before checking again
        }

        int stillOpen = filter(book.fetchOpenFresh(), keys).size();
        Report report = new Report(startedAt, pnl, dryRun, reason, scope, cancelled, passes, openBefore, stillOpen, List.copyOf(legs));
        log.warn("Exit finished ({}, {}): dryRun={} openBefore={} stillOpen={} cancelled={} legs={}",
                reason, scope, dryRun, openBefore, stillOpen, cancelled, legs.size());
        return report;
    }

    /** Closing orders: shorts are bought back, longs are sold. */
    private static List<OrderSpec> specs(List<PositionService.Pos> open, boolean shorts) {
        List<OrderSpec> out = new ArrayList<>();
        for (PositionService.Pos p : open) {
            if (shorts ? p.qty() >= 0 : p.qty() <= 0) continue;
            out.add(new OrderSpec(p.token(), p.exchange(), p.symbol(), p.product(), shorts ? "BUY" : "SELL", Math.abs(p.qty())));
        }
        return out;
    }

    private static List<PositionService.Pos> filter(List<PositionService.Pos> open, Set<String> keys) {
        if (keys == null) return open;
        return open.stream().filter(p -> keys.contains(p.key())).toList();
    }

    private static Set<String> symbolsOf(Set<String> keys) {
        Set<String> out = new HashSet<>();
        for (String k : keys) {
            int bar = k.indexOf('|');
            out.add(bar < 0 ? k : k.substring(0, bar));
        }
        return out;
    }

    // ---------------------------------------------------------------- pending orders

    /** @param symbols only cancel orders for these symbols, or null for every pending order */
    private int cancelPendingOrders(Set<String> symbols) {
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
            if (symbols != null && !symbols.contains(o.tradingSymbol)) continue;
            String variety = o.orderVariety == null || o.orderVariety.isBlank() ? Constants.VARIETY_REGULAR : o.orderVariety;
            futures.add(pool.submit(() -> {
                kite.pace();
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

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
