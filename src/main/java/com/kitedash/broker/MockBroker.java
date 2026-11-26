package com.kitedash.broker;

import com.kitedash.charges.ChargeCalculator;
import com.kitedash.charges.ChargeService;
import com.kitedash.common.Events;
import com.kitedash.common.Num;
import com.kitedash.config.AppProperties;
import com.kitedash.position.PnlMath;
import com.kitedash.position.PositionBook;
import com.kitedash.position.PositionService;
import com.kitedash.store.Db;
import com.kitedash.ticker.TickerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.*;

/**
 * The paper-trading account used whenever dry run is on.
 * Orders fill at once at the live market price (the ask for a buy, the bid for a sell, else the last price),
 * are stored in SQLite so they survive a restart, and are netted into positions exactly like a real account.
 * Positions are priced from the same live tick cache as the real ones.
 */
@Service
public class MockBroker implements PositionBook {
    private static final Logger log = LoggerFactory.getLogger(MockBroker.class);

    /** What the dashboard needs every push: counts let the Mock tab know when to reload the order book. */
    public record Summary(int openCount, int orderCount, long version) {}

    private final Db db;
    private final TickerService ticker;
    private final QuoteService quotes;
    private final AppProperties props;

    private final Object lock = new Object();
    private volatile List<MockLedger.Order> orders; // null until first loaded
    private volatile List<PositionService.Pos> book = List.of();
    private volatile long version;
    private volatile double paidCharges;
    private volatile double exitCharges;

    public MockBroker(Db db, TickerService ticker, QuoteService quotes, AppProperties props) {
        this.db = db;
        this.ticker = ticker;
        this.quotes = quotes;
        this.props = props;
    }

    // ---------------------------------------------------------------- orders

    /**
     * Fills the orders in the given sequence. Prices for all of them come from a single quote call;
     * if that fails, the last traded price from the tick cache is used.
     */
    public List<Leg> execute(List<OrderSpec> specs, String source) {
        if (specs.isEmpty()) return List.of();
        Map<String, QuoteService.Q> q;
        try {
            q = quotes.quotes(specs.stream().map(s -> QuoteService.key(s.exchange(), s.symbol())).toList());
        } catch (RuntimeException e) {
            log.warn("Mock fill: quote call failed, using cached prices: {}", e.getMessage());
            q = Map.of();
        }

        List<Leg> legs = new ArrayList<>();
        synchronized (lock) {
            ensureLoaded();
            List<MockLedger.Order> next = new ArrayList<>(orders);
            for (OrderSpec s : specs) {
                QuoteService.Q quote = q.get(QuoteService.key(s.exchange(), s.symbol()));
                double price = quote != null ? quote.marketPrice(s.buy()) : ticker.ltp(s.token());
                boolean ok = Double.isFinite(price) && price > 0 && s.qty() > 0;
                String status = ok ? "FILLED" : "REJECTED";
                String note = ok ? (quote != null && quote.marketPrice(s.buy()) != quote.ltp() ? (s.buy() ? "at best ask" : "at best bid") : "at last price")
                        : s.qty() <= 0 ? "Quantity must be above zero" : "No price available";
                double px = ok ? Num.round2(price) : 0;
                long ts = System.currentTimeMillis();
                long id = insert(ts, s, px, status, source, note);
                next.add(new MockLedger.Order(id, ts, s.token(), s.exchange(), s.symbol(), s.product(), s.side(), s.qty(), px, status, source, note));
                legs.add(new Leg(s.symbol(), s.side(), s.qty(), status, "M" + id, px, note));
            }
            orders = List.copyOf(next);
            rebuild();
        }
        legs.forEach(l -> log.info("Mock {} {} {} {} @ {} ({})", l.status(), l.side(), l.qty(), l.symbol(), l.price(), source));
        return legs;
    }

    /** Newest first. */
    public List<MockLedger.Order> orders() {
        ensureLoaded();
        List<MockLedger.Order> out = new ArrayList<>(orders);
        Collections.reverse(out);
        return out;
    }

    /** Wipes the mock account: every mock order and position. */
    public void reset() {
        synchronized (lock) {
            db.with(c -> {
                try (Statement s = c.createStatement()) {
                    s.executeUpdate("DELETE FROM mock_order");
                }
                return null;
            });
            orders = List.of();
            rebuild();
        }
        log.info("Mock account reset");
    }

    public Summary summary() {
        ensureLoaded();
        int open = 0;
        for (PositionService.Pos p : book) if (p.open()) open++;
        return new Summary(open, orders.size(), version);
    }

    // ---------------------------------------------------------------- PositionBook

    @Override
    public PositionService.Totals totals() {
        return totals(null);
    }

    @Override
    public PositionService.Totals totals(Set<String> keys) {
        double total = 0;
        int open = 0;
        for (PositionService.Pos p : book) {
            if (keys != null && !keys.contains(p.key())) continue;
            if (p.open()) open++;
            total += PnlMath.pnl(p.sellValue(), p.buyValue(), p.qty(), p.open() ? price(p) : 0, 1.0);
        }
        return new PositionService.Totals(total, open);
    }

    @Override
    public PositionService.Live live() {
        ensureLoaded();
        List<PositionService.Row> rows = new ArrayList<>();
        double total = 0, booked = 0;
        int open = 0;
        for (PositionService.Pos p : book) {
            double ltp = p.open() ? price(p) : Double.NaN;
            if (p.open()) open++;
            double pnl = PnlMath.pnl(p.sellValue(), p.buyValue(), p.qty(), p.open() ? ltp : 0, 1.0);
            total += pnl;
            booked += p.realised();
            rows.add(new PositionService.Row(p.key(), p.token(), p.symbol(), p.exchange(), p.product(), p.qty(), p.avg(), Num.json(ltp), pnl));
        }
        rows.sort(Comparator.comparing((PositionService.Row r) -> r.qty() == 0).thenComparing(PositionService.Row::symbol));
        return new PositionService.Live(rows, total, booked, total - booked, open, 0, "");
    }

    @Override
    public List<PositionService.Pos> fetchOpenFresh() {
        ensureLoaded();
        return book.stream().filter(PositionService.Pos::open).toList();
    }

    /** Mock charges, priced with the same Zerodha formulas as the real account. */
    public ChargeService.Summary charges() {
        boolean on = props.charges().enabled();
        return new ChargeService.Summary(on, on ? paidCharges : 0, on ? exitCharges : 0, on ? paidCharges + exitCharges : 0, "");
    }

    public double chargesTotal() {
        return props.charges().enabled() ? paidCharges + exitCharges : 0;
    }

    // ---------------------------------------------------------------- internals

    /** Live price for a mock position: the newest tick, else the last fill price. Mock testing also works after hours. */
    private double price(PositionService.Pos p) {
        double ltp = ticker.ltp(p.token());
        return Double.isNaN(ltp) ? p.lastPrice() : ltp;
    }

    /** Positions refresh every few seconds after sign-in; re-assert the tick subscription for open mock positions then. */
    @EventListener
    public void onPositionsRefreshed(Events.PositionsRefreshed e) {
        subscribe();
    }

    @Scheduled(fixedDelay = 1000)
    void refreshExitEstimate() {
        if (!props.charges().enabled() || orders == null) return;
        List<ChargeCalculator.Fill> fills = new ArrayList<>();
        for (PositionService.Pos p : book) {
            if (!p.open()) continue;
            ChargeCalculator.Fill f = fill(p.exchange(), p.symbol(), p.qty() < 0, Math.abs(p.qty()) * price(p));
            if (f != null) fills.add(f);
        }
        exitCharges = ChargeCalculator.section(fills, props.charges(), true).total().total();
    }

    private void ensureLoaded() {
        if (orders != null) return;
        synchronized (lock) {
            if (orders != null) return;
            try {
                orders = List.copyOf(db.with(c -> {
                    List<MockLedger.Order> out = new ArrayList<>();
                    try (Statement s = c.createStatement();
                         ResultSet rs = s.executeQuery("SELECT id, ts, token, exchange, symbol, product, side, qty, price, status, source, note FROM mock_order ORDER BY id")) {
                        while (rs.next()) {
                            out.add(new MockLedger.Order(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4), rs.getString(5),
                                    rs.getString(6), rs.getString(7), rs.getInt(8), rs.getDouble(9), rs.getString(10), rs.getString(11), rs.getString(12)));
                        }
                    }
                    return out;
                }));
            } catch (RuntimeException e) {
                log.error("Could not load mock orders: {}", e.getMessage());
                orders = List.of();
            }
            rebuild();
        }
    }

    private long insert(long ts, OrderSpec s, double price, String status, String source, String note) {
        return db.with(c -> {
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO mock_order (ts, token, exchange, symbol, product, side, qty, price, status, source, note) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS)) {
                p.setLong(1, ts);
                p.setLong(2, s.token());
                p.setString(3, s.exchange());
                p.setString(4, s.symbol());
                p.setString(5, s.product());
                p.setString(6, s.side());
                p.setInt(7, s.qty());
                p.setDouble(8, price);
                p.setString(9, status);
                p.setString(10, source);
                p.setString(11, note);
                p.executeUpdate();
                try (ResultSet keys = p.getGeneratedKeys()) {
                    return keys.next() ? keys.getLong(1) : -1L;
                }
            }
        });
    }

    /** Called with the lock held. */
    private void rebuild() {
        book = List.copyOf(MockLedger.positions(orders));
        List<ChargeCalculator.Fill> fills = new ArrayList<>();
        for (MockLedger.Order o : orders) {
            if (!o.filled()) continue;
            ChargeCalculator.Fill f = fill(o.exchange(), o.symbol(), o.buy(), o.qty() * o.price());
            if (f != null) fills.add(f);
        }
        paidCharges = ChargeCalculator.section(fills, props.charges(), true).total().total();
        version++;
        subscribe();
    }

    private void subscribe() {
        Set<Long> tokens = new HashSet<>();
        for (PositionService.Pos p : book) if (p.open()) tokens.add(p.token());
        try {
            ticker.setSubscription("mock", tokens, false);
        } catch (RuntimeException e) {
            log.debug("Mock subscription: {}", e.getMessage());
        }
    }

    private static ChargeCalculator.Fill fill(String exchange, String symbol, boolean buy, double value) {
        ChargeCalculator.Kind kind = ChargeService.kind(exchange, symbol);
        return kind == null ? null : new ChargeCalculator.Fill("BFO".equals(exchange), kind, buy, value);
    }
}
