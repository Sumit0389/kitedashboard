package com.kitedash.premium;

import com.kitedash.auth.KiteSession;
import com.kitedash.broker.KiteOrders;
import com.kitedash.broker.Leg;
import com.kitedash.broker.OrderRouter;
import com.kitedash.broker.OrderSpec;
import com.kitedash.config.AppProperties;
import com.kitedash.position.PositionService;
import com.kitedash.risk.RiskEngine;
import com.zerodhatech.kiteconnect.utils.Constants;
import com.zerodhatech.models.Order;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;

/**
 * Premium Drop orders in the main app. Market orders go through the {@link OrderRouter}, so dry run is honoured;
 * the stop-loss order, order status and cancels are LIVE only (in dry run the strategy watches the stop itself).
 */
@Component
public class KitePremiumBroker implements PremiumDropBroker {
    private final OrderRouter router;
    private final KiteOrders kite;
    private final KiteSession session;
    private final RiskEngine risk;
    private final PositionService positions;
    private final AppProperties props;

    public KitePremiumBroker(OrderRouter router, KiteOrders kite, KiteSession session, RiskEngine risk,
                             PositionService positions, AppProperties props) {
        this.router = router;
        this.kite = kite;
        this.session = session;
        this.risk = risk;
        this.positions = positions;
        this.props = props;
    }

    @Override
    public String mode() {
        return risk.dryRun() ? DRY_RUN : LIVE;
    }

    @Override
    public Leg send(OrderSpec spec, String mode) {
        return router.sequential(List.of(spec), !LIVE.equals(mode), props.strategy().tag(), "Premium Drop").get(0);
    }

    @Override
    public Fill fill(String orderIds) {
        int qty = 0;
        double value = 0;
        boolean pending = false;
        StringBuilder why = new StringBuilder();
        for (String id : orderIds.split(",")) {
            if (id.isBlank()) continue;
            Order o = latest(id.trim());
            String st = status(o);
            int filled = (int) num(o.filledQuantity);
            qty += filled;
            value += filled * num(o.averagePrice);
            if (!st.equals("COMPLETE") && !st.equals("CANCELLED") && !st.equals("REJECTED")) pending = true;
            if (st.equals("REJECTED") || st.equals("CANCELLED")) {
                if (!why.isEmpty()) why.append("; ");
                why.append(st.toLowerCase(Locale.ROOT)).append(o.statusMessage == null ? "" : ": " + o.statusMessage);
            }
        }
        if (pending) return new Fill(Fill.PENDING, qty, 0, "");
        if (qty > 0) return new Fill(Fill.COMPLETE, qty, value / qty, why.toString());
        return new Fill(Fill.FAILED, 0, 0, why.isEmpty() ? "no fill" : why.toString());
    }

    @Override
    public String placeStop(OrderSpec buy, double trigger, double limit) {
        try {
            return kite.placeStopLoss(buy, trigger, limit, props.strategy().tag());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted before placing the stop-loss");
        }
    }

    @Override
    public Fill stopState(String orderId) {
        return fill(orderId);
    }

    @Override
    public void cancelStop(String orderId) {
        try {
            kite.pace();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted before cancelling");
        }
        session.call(k -> k.cancelOrder(orderId, Constants.VARIETY_REGULAR));
    }

    @Override
    public int shortQty(String symbol, String product, String mode) {
        if (!LIVE.equals(mode)) return -1;
        PositionService.Live live = positions.live();
        if (live.error() != null && !live.error().isBlank()) return -1;
        for (PositionService.Row r : live.rows()) {
            if (r.symbol().equals(symbol) && r.product().equalsIgnoreCase(product)) return r.qty() < 0 ? -r.qty() : 0;
        }
        return 0;
    }

    private Order latest(String id) {
        List<Order> history = session.call(k -> k.getOrderHistory(id));
        if (history == null || history.isEmpty()) throw new IllegalStateException("order " + id + " not found");
        return history.get(history.size() - 1);
    }

    private static String status(Order o) {
        return o.status == null ? "" : o.status.trim().toUpperCase(Locale.ROOT);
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
