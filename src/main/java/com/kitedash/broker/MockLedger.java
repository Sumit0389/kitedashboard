package com.kitedash.broker;

import com.kitedash.position.PositionBook;
import com.kitedash.position.PositionService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns the mock order history into net positions, the way a broker does: one net position per symbol and product,
 * buy and sell values accumulated, and booked P&L by the average-cost method.
 * Pure arithmetic, so it is unit tested without Kite or a database.
 */
public final class MockLedger {
    private MockLedger() {}

    /** One stored mock order. Only FILLED orders change positions. */
    public record Order(long id, long ts, long token, String exchange, String symbol, String product, String side, int qty,
                        double price, String status, String source, String note) {
        public boolean filled() { return "FILLED".equals(status); }
        public boolean buy() { return "BUY".equals(side); }
    }

    private static final class Acc {
        long token;
        String symbol, exchange, product;
        int qty;
        double buyValue, sellValue, avg, realised, last;
    }

    public static List<PositionService.Pos> positions(List<Order> orders) {
        Map<String, Acc> book = new LinkedHashMap<>();
        for (Order o : orders) {
            if (!o.filled() || o.qty() <= 0) continue;
            Acc a = book.computeIfAbsent(PositionBook.key(o.symbol(), o.product()), k -> {
                Acc n = new Acc();
                n.token = o.token();
                n.symbol = o.symbol();
                n.exchange = o.exchange();
                n.product = o.product();
                return n;
            });
            apply(a, o.buy() ? o.qty() : -o.qty(), o.price());
        }
        List<PositionService.Pos> out = new ArrayList<>(book.size());
        for (Acc a : book.values()) {
            out.add(new PositionService.Pos(a.token, a.symbol, a.exchange, a.product, a.qty, a.buyValue, a.sellValue,
                    1.0, a.last, a.qty == 0 ? 0 : a.avg, 0, a.realised));
        }
        return out;
    }

    /** Applies a signed fill (positive buys, negative sells) to a position. */
    static void apply(Acc a, int d, double price) {
        if (d > 0) a.buyValue += d * price; else a.sellValue += -d * price;
        a.last = price;

        if (a.qty == 0 || Integer.signum(a.qty) == Integer.signum(d)) {
            // opening or adding: new average cost
            int total = Math.abs(a.qty) + Math.abs(d);
            a.avg = (a.avg * Math.abs(a.qty) + price * Math.abs(d)) / total;
            a.qty += d;
            return;
        }
        // reducing, closing or flipping
        int closing = Math.min(Math.abs(d), Math.abs(a.qty));
        a.realised += closing * (price - a.avg) * Integer.signum(a.qty);
        int leftover = Math.abs(d) - closing;
        a.qty += d;
        if (a.qty == 0) a.avg = 0;
        else if (leftover > 0) a.avg = price; // flipped through zero: the remainder opens at this price
    }
}
