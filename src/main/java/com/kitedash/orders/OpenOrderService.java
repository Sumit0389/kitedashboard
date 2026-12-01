package com.kitedash.orders;

import com.kitedash.auth.KiteSession;
import com.kitedash.broker.KiteOrders;
import com.kitedash.common.Errors;
import com.kitedash.common.Events;
import com.kitedash.risk.RiskEngine;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.utils.Constants;
import com.zerodhatech.models.Order;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The Open orders tab: every order Kite reports as not yet finished (not COMPLETE, CANCELLED or REJECTED),
 * from any source (this app, the Kite app, the web). Read with getOrders every few seconds and right after any order update.
 * Cancelling respects dry run: with dry run on, the cancels are only logged.
 */
@Service
public class OpenOrderService {
    private static final Logger log = LoggerFactory.getLogger(OpenOrderService.class);
    private static final Set<String> FINISHED = Set.of("COMPLETE", "CANCELLED", "REJECTED");
    private static final Set<String> CANCELLABLE = Set.of("OPEN", "TRIGGER PENDING", "AMO REQ RECEIVED");

    public record OpenOrder(String orderId, String variety, long ts, String symbol, String exchange, String side,
                            int qty, int filled, int pending, String type, String product, double price, double trigger,
                            String status, String tag, String message, boolean cancellable) {}

    public record View(List<OpenOrder> orders, long updatedAt, String error) {}

    public record CancelResult(boolean dryRun, int requested, int cancelled, List<String> problems) {}

    private final KiteSession session;
    private final KiteOrders kite;
    private final RiskEngine risk;

    private final ReentrantLock refreshLock = new ReentrantLock();
    private final AtomicBoolean debouncing = new AtomicBoolean();
    private volatile List<OpenOrder> open = List.of();
    private volatile long updatedAt;
    private volatile String error = "";

    public OpenOrderService(KiteSession session, KiteOrders kite, RiskEngine risk) {
        this.session = session;
        this.kite = kite;
        this.risk = risk;
    }

    // ---------------------------------------------------------------- refresh

    @Scheduled(fixedDelay = 3000)
    void poll() {
        if (session.isActive()) safeRefresh();
    }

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

    @EventListener
    public void onSessionEnded(Events.SessionEnded e) {
        open = List.of();
        updatedAt = 0;
        error = "";
    }

    private void safeRefresh() {
        if (!refreshLock.tryLock()) return;
        try {
            fetch();
        } catch (RuntimeException e) {
            error = e.getMessage();
            log.warn("Could not read open orders: {}", e.getMessage());
        } finally {
            refreshLock.unlock();
        }
    }

    /** Reads every order from Kite and keeps the unfinished ones, newest first. Returns the raw orders for cancelling. */
    private List<Order> fetch() {
        List<Order> all = session.call(KiteConnect::getOrders);
        List<OpenOrder> out = new ArrayList<>();
        for (Order o : all) {
            if (o == null || o.status == null || FINISHED.contains(o.status.trim().toUpperCase())) continue;
            out.add(toView(o));
        }
        out.sort(Comparator.comparingLong(OpenOrder::ts).reversed());
        open = List.copyOf(out);
        updatedAt = System.currentTimeMillis();
        error = "";
        return all;
    }

    // ---------------------------------------------------------------- reads

    public int count() {
        return open.size();
    }

    public View view(boolean fresh) {
        if (fresh && session.isActive()) {
            refreshLock.lock();
            try {
                fetch();
            } catch (RuntimeException e) {
                error = e.getMessage();
            } finally {
                refreshLock.unlock();
            }
        }
        return new View(open, updatedAt, error);
    }

    // ---------------------------------------------------------------- cancel

    /** @param ids the orders to cancel, or null for every cancellable open order */
    public CancelResult cancel(Collection<String> ids) {
        if (!session.isActive()) throw new Errors.NotLoggedIn();
        if (ids != null && ids.isEmpty()) throw new Errors.BadRequest("Tick at least one order first.");
        boolean dryRun = risk.dryRun();

        List<Order> all;
        refreshLock.lock();
        try {
            all = fetch(); // act on what Kite says right now, never on the cached list
        } finally {
            refreshLock.unlock();
        }
        Map<String, Order> byId = new HashMap<>();
        for (Order o : all) if (o != null && o.orderId != null) byId.put(o.orderId, o);

        List<Order> targets = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        if (ids == null) {
            for (Order o : all) if (o != null && cancellable(o)) targets.add(o);
        } else {
            for (String id : new LinkedHashSet<>(ids)) {
                Order o = byId.get(id);
                if (o == null) problems.add(id + ": not found in today's orders");
                else if (!cancellable(o)) problems.add(id + " (" + o.tradingSymbol + "): status is " + o.status + ", it cannot be cancelled");
                else targets.add(o);
            }
        }

        int done = 0;
        for (Order o : targets) {
            String variety = o.orderVariety == null || o.orderVariety.isBlank() ? Constants.VARIETY_REGULAR : o.orderVariety;
            if (dryRun) {
                log.warn("DRY RUN: would cancel order {} ({} {} {} {})", o.orderId, variety, o.transactionType, o.quantity, o.tradingSymbol);
                done++;
                continue;
            }
            try {
                kite.pace();
                boolean child = o.parentOrderId != null && !o.parentOrderId.isBlank();
                session.call(k -> child ? k.cancelOrder(o.orderId, o.parentOrderId, variety) : k.cancelOrder(o.orderId, variety));
                log.warn("Cancelled order {} ({} {} {})", o.orderId, o.transactionType, o.quantity, o.tradingSymbol);
                done++;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                problems.add(o.orderId + ": interrupted before cancelling");
                break;
            } catch (RuntimeException e) {
                problems.add(o.orderId + " (" + o.tradingSymbol + "): " + e.getMessage());
            }
        }
        if (!dryRun) safeRefresh();
        return new CancelResult(dryRun, ids == null ? targets.size() : ids.size(), done, problems);
    }

    // ---------------------------------------------------------------- helpers

    private static boolean cancellable(Order o) {
        return o.status != null && CANCELLABLE.contains(o.status.trim().toUpperCase());
    }

    private static OpenOrder toView(Order o) {
        long ts = o.orderTimestamp != null ? o.orderTimestamp.getTime() : o.exchangeTimestamp != null ? o.exchangeTimestamp.getTime() : 0;
        String variety = o.orderVariety == null || o.orderVariety.isBlank() ? Constants.VARIETY_REGULAR : o.orderVariety;
        return new OpenOrder(o.orderId, variety, ts, o.tradingSymbol, o.exchange, o.transactionType,
                (int) num(o.quantity), (int) num(o.filledQuantity), (int) num(o.pendingQuantity), o.orderType, o.product,
                num(o.price), num(o.triggerPrice), o.status, o.tag == null ? "" : o.tag,
                o.statusMessage == null ? "" : o.statusMessage, cancellable(o));
    }

    private static double num(String s) {
        if (s == null || s.isBlank()) return 0;
        try {
            return Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
