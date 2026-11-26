package com.kitedash.charges;

import com.kitedash.auth.KiteSession;
import com.kitedash.common.Events;
import com.kitedash.config.AppProperties;
import com.kitedash.position.PositionService;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.models.Order;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Works out what today's trading has cost, from the order history Kite reports.
 * Two parts: charges already incurred by executed orders, and an estimate of what closing every open position would add.
 * Only NFO and BFO futures and options are priced; anything else is counted as skipped.
 */
@Service
public class ChargeService {
    private static final Logger log = LoggerFactory.getLogger(ChargeService.class);

    public record OrderLine(long ts, String symbol, String exchange, String kind, String side, int qty, double price,
                            double value, double charges) {}

    public record View(boolean enabled, ChargeCalculator.Section paid, ChargeCalculator.Section exit, double paidTotal,
                       double exitTotal, double total, int skippedOrders, List<OrderLine> orders, String error, long updatedAt) {}

    /** The small version that rides along with every dashboard update. */
    public record Summary(boolean enabled, double paidTotal, double exitTotal, double total, String error) {}

    private final KiteSession session;
    private final PositionService positions;
    private final AppProperties props;

    private final AtomicBoolean debouncing = new AtomicBoolean();
    private volatile List<ChargeCalculator.Fill> fills = List.of();
    private volatile List<OrderLine> lines = List.of();
    private volatile ChargeCalculator.Section paid = ChargeCalculator.Section.EMPTY;
    private volatile double exitTotal;
    private volatile int skipped;
    private volatile String error = "";
    private volatile long updatedAt;

    public ChargeService(KiteSession session, PositionService positions, AppProperties props) {
        this.session = session;
        this.positions = positions;
        this.props = props;
    }

    // ---------------------------------------------------------------- refresh

    @EventListener
    public void onSessionStarted(Events.SessionStarted e) {
        Thread.startVirtualThread(this::safeRefresh);
    }

    @EventListener
    public void onSessionEnded(Events.SessionEnded e) {
        fills = List.of();
        lines = List.of();
        paid = ChargeCalculator.Section.EMPTY;
        exitTotal = 0;
        skipped = 0;
    }

    /** An order changed, so charges probably did too. Debounced like the position refresh. */
    @EventListener
    public void onOrderUpdated(Events.OrderUpdated e) {
        if (!props.charges().enabled() || !debouncing.compareAndSet(false, true)) return;
        Thread.startVirtualThread(() -> {
            try {
                Thread.sleep(500);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } finally {
                debouncing.set(false);
            }
            safeRefresh();
        });
    }

    @Scheduled(fixedDelayString = "${app.charges.orders-refresh-ms}")
    void poll() {
        if (session.isActive()) safeRefresh();
    }

    /** Keeps the "if everything were closed now" estimate fresh for the risk engine, without touching the network. */
    @Scheduled(fixedDelay = 1000)
    void refreshEstimate() {
        if (!props.charges().enabled() || !session.isActive()) {
            exitTotal = 0;
            return;
        }
        exitTotal = ChargeCalculator.section(exitFills(positions.live()), props.charges(), true).total().total();
    }

    private void safeRefresh() {
        if (!props.charges().enabled()) return;
        try {
            List<Order> orders = session.call(KiteConnect::getOrders);
            List<ChargeCalculator.Fill> f = new ArrayList<>();
            List<OrderLine> l = new ArrayList<>();
            int skip = 0;
            for (Order o : orders) {
                int filled = (int) parse(o.filledQuantity);
                if (filled <= 0) continue;
                ChargeCalculator.Kind kind = kind(o.exchange, o.tradingSymbol);
                if (kind == null) { skip++; continue; }
                double price = parse(o.averagePrice);
                ChargeCalculator.Fill fill = new ChargeCalculator.Fill("BFO".equals(o.exchange), kind,
                        "BUY".equalsIgnoreCase(o.transactionType), filled * price);
                f.add(fill);
                long ts = o.exchangeTimestamp != null ? o.exchangeTimestamp.getTime() : o.orderTimestamp != null ? o.orderTimestamp.getTime() : 0;
                l.add(new OrderLine(ts, o.tradingSymbol, o.exchange, kind.name(), fill.buy() ? "BUY" : "SELL", filled, price,
                        fill.value(), ChargeCalculator.single(fill, props.charges())));
            }
            l.sort(Comparator.comparingLong(OrderLine::ts));
            fills = List.copyOf(f);
            lines = List.copyOf(l);
            paid = ChargeCalculator.section(f, props.charges(), true);
            skipped = skip;
            error = "";
            updatedAt = System.currentTimeMillis();
        } catch (RuntimeException e) {
            error = e.getMessage();
            log.warn("Could not read orders for charges: {}", e.getMessage());
        }
    }

    // ---------------------------------------------------------------- reads

    /** Charges already incurred plus the estimated cost of closing everything now. Cheap enough for the risk engine. */
    public double cachedTotal() {
        return props.charges().enabled() ? paid.total().total() + exitTotal : 0.0;
    }

    public Summary summary() {
        double p = paid.total().total();
        return new Summary(props.charges().enabled(), p, exitTotal, p + exitTotal, error);
    }

    public View view() {
        ChargeCalculator.Section exit = ChargeCalculator.section(exitFills(positions.live()), props.charges(), true);
        double p = paid.total().total(), x = exit.total().total();
        return new View(props.charges().enabled(), paid, exit, p, x, p + x, skipped, lines, error, updatedAt);
    }

    // ---------------------------------------------------------------- helpers

    /** The orders that would close every open position at the latest price. */
    private List<ChargeCalculator.Fill> exitFills(PositionService.Live live) {
        List<ChargeCalculator.Fill> out = new ArrayList<>();
        for (PositionService.Row r : live.rows()) {
            if (r.qty() == 0) continue;
            ChargeCalculator.Kind kind = kind(r.exchange(), r.symbol());
            if (kind == null) continue;
            double price = r.ltp() != null ? r.ltp() : r.avg();
            out.add(new ChargeCalculator.Fill("BFO".equals(r.exchange()), kind, r.qty() < 0, Math.abs(r.qty()) * price));
        }
        return out;
    }

    public static ChargeCalculator.Kind kind(String exchange, String symbol) {
        if (!"NFO".equals(exchange) && !"BFO".equals(exchange)) return null;
        if (symbol == null) return null;
        if (symbol.endsWith("CE") || symbol.endsWith("PE")) return ChargeCalculator.Kind.OPTIONS;
        if (symbol.endsWith("FUT")) return ChargeCalculator.Kind.FUTURES;
        return null;
    }

    private static double parse(String s) {
        if (s == null || s.isBlank()) return 0;
        try {
            return Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
