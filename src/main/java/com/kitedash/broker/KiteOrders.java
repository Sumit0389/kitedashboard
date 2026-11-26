package com.kitedash.broker;

import com.kitedash.auth.KiteSession;
import com.kitedash.config.AppProperties;
import com.zerodhatech.kiteconnect.utils.Constants;
import com.zerodhatech.models.BulkOrderResponse;
import com.zerodhatech.models.Order;
import com.zerodhatech.models.OrderParams;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** The only place that sends real orders to Zerodha. Every call is paced to stay under Kite's order rate limit. */
@Component
public class KiteOrders {
    private static final Logger log = LoggerFactory.getLogger(KiteOrders.class);

    private final KiteSession session;
    private final AppProperties props;
    private final ReentrantLock paceLock = new ReentrantLock();
    private long nextSlotNanos;

    public KiteOrders(KiteSession session, AppProperties props) {
        this.session = session;
        this.props = props;
    }

    /** Sends one MARKET order. Never throws: failures come back as a FAILED leg. */
    public Leg place(OrderSpec s, String tag) {
        OrderParams op = new OrderParams();
        op.exchange = s.exchange();
        op.tradingsymbol = s.symbol();
        op.transactionType = s.buy() ? Constants.TRANSACTION_TYPE_BUY : Constants.TRANSACTION_TYPE_SELL;
        op.quantity = s.qty();
        op.product = s.product();
        op.orderType = Constants.ORDER_TYPE_MARKET;
        op.validity = Constants.VALIDITY_DAY;
        op.tag = tag;
        op.marketProtection = props.risk().marketProtection();

        try {
            pace();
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
            return new Leg(s.symbol(), s.side(), s.qty(), status, String.join(",", ids), 0, String.join("; ", problems));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Leg(s.symbol(), s.side(), s.qty(), "FAILED", "", 0, "Interrupted before sending");
        } catch (RuntimeException e) {
            log.error("Order failed for {} {} {}: {}", s.side(), s.qty(), s.symbol(), e.getMessage());
            return new Leg(s.symbol(), s.side(), s.qty(), "FAILED", "", 0, e.getMessage());
        }
    }

    /** Spaces order calls at least orderIntervalMs apart across all threads. */
    public void pace() throws InterruptedException {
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
}
