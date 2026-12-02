package com.kitedash.premium;

import com.kitedash.auth.KiteSession;
import com.kitedash.broker.Leg;
import com.kitedash.broker.OrderSpec;
import com.kitedash.broker.QuoteService;
import com.kitedash.common.Errors;
import com.kitedash.common.MarketClock;
import com.kitedash.config.AppProperties;
import com.kitedash.market.Index;
import com.kitedash.market.InstrumentService;
import com.kitedash.ticker.TickerService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The Premium Drop strategy (rules in {@link PremiumDrop}). One run per day, on one instrument, only on a day the
 * user said yes to. A one-second loop moves the run through its phases; live ticks wake the loop early so an entry or
 * a stop is not a second late. The run is saved after every change, so a restart picks up where it left off.
 */
@Service
public class PremiumDropService {
    private static final Logger log = LoggerFactory.getLogger(PremiumDropService.class);
    static final String PRODUCT = "NRML";
    private static final String OWNER = "premium-drop";
    private static final int MAX_EVENTS = 80;

    public enum Phase {
        SCHEDULED, WATCHING, ENTERING, SOLD, STOPPED_OUT, SQUARED_OFF, NO_TRADE, EXITED, FAILED;

        boolean done() {
            return this == STOPPED_OUT || this == SQUARED_OFF || this == NO_TRADE || this == EXITED || this == FAILED;
        }
    }

    // ---------------------------------------------------------------- views

    public record Settings(String index, String startTime, int lots, String product) {}

    public record SideView(String kind, double strike, String symbol, double marked, double level, Double ltp,
                           Double movePct, String state) {}

    public record TradeView(String kind, String symbol, int qty, double sellPrice, String sellIds, double trigger, double limit,
                            String stopOrderId, boolean appStop, Double ltp, Double pnl, double exitPrice, String exitIds) {}

    public record EventView(long at, String text) {}

    public record View(Settings settings, String today, boolean weekday, boolean answered, boolean runToday, boolean ask,
                       String phase, String message, String mode, String runMode, String expiry, int lotSize,
                       double rangeMin, double rangeMax, List<SideView> sides, TradeView trade, List<EventView> events,
                       String watchUntil, String squareOff, long now, boolean sessionActive) {}

    public record TodayRequest(Boolean run, String index, String startTime, Integer lots) {}

    public record SettingsRequest(String index, String startTime, Integer lots) {}

    // ---------------------------------------------------------------- state

    /** One side of today's run: the marked option. */
    static final class Side {
        String kind;      // CE or PE
        double strike;
        long token;
        String symbol;
        double marked;
        double level;
    }

    /** Today's run. Mutated only under {@link #lock}. */
    static final class Run {
        LocalDate date;
        Phase phase = Phase.SCHEDULED;
        String message = "";
        String index;
        LocalTime start;
        int lots;
        String mode = "";
        String expiry = "";
        int lotSize;
        Side call;
        Side put;
        String soldKind = "";
        int qty;
        String sellIds = "";
        double sellPrice;
        long enteredAt;
        double trigger;
        double limit;
        String stopId = "";
        boolean appStop;
        String exitIds = "";
        double exitPrice;
        int exitAttempts;
        long lastStopCheck;
        long lastPositionCheck;
        int flatReadings;
        boolean slowFillNoted;
        /** Set when a buy-back has to wait (stop-loss still being cancelled, or the order failed); the loop retries it. */
        Phase exitEnd;
        String exitWhy = "";
        final Deque<EventView> events = new ArrayDeque<>();

        Side sold() {
            return "CE".equals(soldKind) ? call : "PE".equals(soldKind) ? put : null;
        }
    }

    private final InstrumentService instruments;
    private final TickerService ticker;
    private final QuoteService quotes;
    private final KiteSession session;
    private final MarketClock clock;
    private final AppProperties props;
    private final PremiumDropBroker broker;
    private final Path file;

    private final Object lock = new Object();
    private final ScheduledExecutorService loop = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "premium-drop");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean kicked = new AtomicBoolean();
    private volatile boolean running;

    // settings, guarded by lock
    private Index index = Index.NIFTY;
    private LocalTime start = PremiumDrop.DEFAULT_START;
    private int lots = 1;
    private LocalDate answerDate;
    private boolean runToday;
    private Run run;

    /** Read by the tick listener without the lock. */
    private volatile long[] hotTokens = new long[0];
    private long lastSubscribeAt;

    public PremiumDropService(InstrumentService instruments, TickerService ticker, QuoteService quotes, KiteSession session,
                              MarketClock clock, AppProperties props, PremiumDropBroker broker) {
        this.instruments = instruments;
        this.ticker = ticker;
        this.quotes = quotes;
        this.session = session;
        this.clock = clock;
        this.props = props;
        this.broker = broker;
        this.file = Path.of(props.dataDir()).resolve("premium-drop.properties");
        load();
    }

    @PostConstruct
    void begin() {
        running = true;
        ticker.addTickListener(this::onTicks);
        loop.scheduleWithFixedDelay(this::safeStep, 2, 1, TimeUnit.SECONDS);
    }

    @PreDestroy
    void shutdown() {
        loop.shutdownNow();
    }

    // ---------------------------------------------------------------- API

    public View view() {
        synchronized (lock) {
            rollDay();
            return buildView();
        }
    }

    /** The answer to "Run Premium Drop today?", with the settings to run it with. */
    public View answer(TodayRequest r) {
        if (r == null || r.run() == null) throw new Errors.BadRequest("Say yes or no.");
        synchronized (lock) {
            rollDay();
            LocalDate today = clock.today();
            if (r.run()) {
                if (!weekday(today)) throw new Errors.BadRequest("The market is closed today.");
                if (!clock.now().toLocalTime().isBefore(PremiumDrop.WATCH_UNTIL)) {
                    throw new Errors.BadRequest("It is past 14:30, too late to start Premium Drop today.");
                }
                if (run != null && run.phase != Phase.SCHEDULED) {
                    throw new Errors.Conflict("Today's run has already " + (run.phase.done() ? "finished" : "started") + ". It runs once a day.");
                }
                applySettings(r.index(), r.startTime(), r.lots());
                answerDate = today;
                runToday = true;
                if (run == null) {
                    run = new Run();
                    run.date = today;
                }
                run.index = index.name();
                run.start = start;
                run.lots = lots;
                run.phase = Phase.SCHEDULED;
                LocalTime now = clock.now().toLocalTime();
                run.message = now.isBefore(start)
                        ? "Scheduled: marks " + index + " at " + start + "."
                        : "Scheduled: the start time has passed, so it marks " + index + " now.";
                event(run, "Scheduled for today: " + index + " at " + start + ", " + lots + (lots == 1 ? " lot" : " lots") + ".");
            } else {
                if (run != null) {
                    switch (run.phase) {
                        case ENTERING, SOLD -> throw new Errors.Conflict("A position is open. Use Stop strategy to buy it back.");
                        case SCHEDULED -> run = null;
                        case WATCHING -> finish(run, Phase.EXITED, "Turned off for today before any trade.");
                        default -> { }
                    }
                }
                if (r.index() != null || r.startTime() != null || r.lots() != null) applySettings(r.index(), r.startTime(), r.lots());
                answerDate = today;
                runToday = false;
            }
            save();
            kick();
            return buildView();
        }
    }

    /** Changes the saved settings without answering for today. Locked once today's run has marked its strikes. */
    public View settings(SettingsRequest r) {
        synchronized (lock) {
            rollDay();
            if (run != null && !run.phase.done() && run.phase != Phase.SCHEDULED) {
                throw new Errors.Conflict("Today's run is in progress. Settings can change after it finishes.");
            }
            applySettings(r.index(), r.startTime(), r.lots());
            if (run != null && run.phase == Phase.SCHEDULED) {
                run.index = index.name();
                run.start = start;
                run.lots = lots;
                run.message = "Scheduled: marks " + index + " at " + start + ".";
                event(run, "Settings changed: " + index + " at " + start + ", " + lots + (lots == 1 ? " lot" : " lots") + ".");
            }
            save();
            return buildView();
        }
    }

    /** Stop strategy: before a trade it just stops; with a position open it cancels the stop-loss and buys back now. */
    public View stop() {
        synchronized (lock) {
            rollDay();
            if (run == null || run.phase.done()) throw new Errors.BadRequest("Premium Drop is not running.");
            switch (run.phase) {
                case SCHEDULED, WATCHING -> finish(run, Phase.EXITED, "Stopped by you before any trade.");
                case ENTERING -> throw new Errors.Conflict("The sell order is being confirmed. Try again in a moment.");
                case SOLD -> buyBack(run, Phase.EXITED, "Stopped by you");
                default -> { }
            }
            runToday = false;
            save();
            return buildView();
        }
    }

    // ---------------------------------------------------------------- loop

    private void onTicks() {
        long[] tokens = hotTokens;
        if (tokens.length == 0) return;
        kick();
    }

    private void kick() {
        if (running && kicked.compareAndSet(false, true)) loop.execute(this::safeStep);
    }

    private void safeStep() {
        kicked.set(false);
        try {
            step();
        } catch (RuntimeException e) {
            log.error("Premium Drop step failed", e);
        }
    }

    void step() {
        synchronized (lock) {
            rollDay();
            Run r = run;
            if (r == null || r.phase.done()) {
                hot(List.of());
                return;
            }
            if (!session.isActive()) return;
            LocalTime now = clock.now().toLocalTime();
            switch (r.phase) {
                case SCHEDULED -> {
                    if (!now.isBefore(PremiumDrop.WATCH_UNTIL)) finish(r, Phase.NO_TRADE, "It was past 14:30 before the strikes could be marked.");
                    else if (!now.isBefore(r.start) && instruments.ready()) mark(r, now);
                }
                case WATCHING -> {
                    if (!now.isBefore(PremiumDrop.WATCH_UNTIL)) finish(r, Phase.NO_TRADE, "Neither side fell 10% by 14:30. No trade today.");
                    else watch(r);
                }
                case ENTERING -> confirmSell(r);
                case SOLD -> {
                    if (!now.isBefore(PremiumDrop.SQUARE_OFF)) buyBack(r, Phase.SQUARED_OFF, "15:14 square-off");
                    else if (r.exitEnd != null) buyBack(r, r.exitEnd, r.exitWhy);
                    else guard(r);
                }
                default -> { }
            }
            subscribe(r);
        }
    }

    // ---------------------------------------------------------------- phases

    private void mark(Run r, LocalTime now) {
        Index ix = Index.valueOf(r.index);
        List<LocalDate> expiries = instruments.expiries(ix);
        if (expiries.isEmpty()) {
            finish(r, Phase.NO_TRADE, "No " + ix + " options found.");
            return;
        }
        LocalDate expiry = expiries.get(0);
        InstrumentService.Book book = instruments.book(ix, expiry).orElse(null);
        double spot = ticker.ltp(ix.spotToken(props.market()));
        if (book == null || book.size() == 0) {
            finish(r, Phase.NO_TRADE, "No " + ix + " strikes for " + expiry + ".");
            return;
        }
        Map<String, QuoteService.Q> q;
        List<InstrumentService.Strike> strikes = new ArrayList<>();
        try {
            if (!Double.isFinite(spot)) {
                QuoteService.Q s = quotes.quotes(List.of(ix.spotKey())).get(ix.spotKey());
                if (s == null || !(s.ltp() > 0)) throw new IllegalStateException("no " + ix + " price yet");
                spot = s.ltp();
            }
            int atm = book.nearest(spot);
            int from = Math.max(0, atm - PremiumDrop.STRIKES_EACH_SIDE), to = Math.min(book.size() - 1, atm + PremiumDrop.STRIKES_EACH_SIDE);
            List<String> keys = new ArrayList<>();
            for (int i = from; i <= to; i++) {
                InstrumentService.Strike s = book.at(i);
                strikes.add(s);
                keys.add(QuoteService.key(ix.optionsExchange, s.call().symbol()));
                keys.add(QuoteService.key(ix.optionsExchange, s.put().symbol()));
            }
            q = quotes.quotes(keys);
        } catch (RuntimeException e) {
            // try again on the next pass; give up only when the watch window closes
            if (!Objects.equals(r.message, "Waiting for prices to mark the strikes: " + e.getMessage())) {
                r.message = "Waiting for prices to mark the strikes: " + e.getMessage();
                event(r, r.message);
                save();
            }
            return;
        }

        List<PremiumDrop.Priced> calls = new ArrayList<>(), puts = new ArrayList<>();
        for (InstrumentService.Strike s : strikes) {
            calls.add(priced(ix, s.price(), s.call(), q));
            puts.add(priced(ix, s.price(), s.put(), q));
        }
        PremiumDrop.Range range = PremiumDrop.range(ix);
        PremiumDrop.Priced ce = PremiumDrop.pick(calls, range);
        PremiumDrop.Priced pe = PremiumDrop.pick(puts, range);
        r.expiry = expiry.toString();
        String late = now.isAfter(r.start.plusMinutes(1)) ? " (late: the app was not ready at " + r.start + ")" : "";
        if (ce == null && pe == null) {
            finish(r, Phase.NO_TRADE, "No call or put of " + ix + " " + expiry + " was priced between " + money(range.min()) + " and " + money(range.max()) + ". No trade today.");
            return;
        }
        r.call = side("CE", ce);
        r.put = side("PE", pe);
        r.lotSize = (ce != null ? ce : pe).lotSize();
        r.phase = Phase.WATCHING;
        for (Side s : sides(r)) {
            event(r, "Marked " + s.symbol + " at " + money(s.marked) + ", sells at " + money(s.level) + " or lower" + late + ".");
        }
        if (r.call == null) event(r, "No call was priced in range, only the put is watched.");
        if (r.put == null) event(r, "No put was priced in range, only the call is watched.");
        r.message = "Watching both sides until 14:30. The first to fall 10% is sold.";
        if (r.call == null || r.put == null) r.message = "Watching one side until 14:30.";
        log.info("Premium Drop marked {} {}: CE {} PE {}", ix, expiry, ce, pe);
        save();
        subscribe(r);
    }

    private void watch(Run r) {
        Side best = null;
        double bestMove = 0;
        for (Side s : sides(r)) {
            double ltp = ltp(s.token);
            if (!PremiumDrop.dropped(ltp, s.level)) continue;
            double move = (ltp - s.marked) / s.marked;
            if (best == null || move < bestMove) {
                best = s;
                bestMove = move;
            }
        }
        if (best != null) enter(r, best);
    }

    private void enter(Run r, Side s) {
        double ltp = ltp(s.token);
        Index ix = Index.valueOf(r.index);
        int qty = r.lots * r.lotSize;
        String mode = broker.mode();
        // saved before the order goes out, so a restart can never send a second sell
        r.phase = Phase.ENTERING;
        r.mode = mode;
        r.soldKind = s.kind;
        r.qty = qty;
        r.enteredAt = System.currentTimeMillis();
        event(r, s.symbol + " fell to " + money(ltp) + " (mark " + money(s.marked) + "). Selling " + qty + " at market"
                + (PremiumDropBroker.LIVE.equals(mode) ? "." : PremiumDropBroker.DRY_RUN.equals(mode) ? " (dry run, only logged)." : " (mock account)."));
        save();

        Leg leg = broker.send(new OrderSpec(s.token, ix.optionsExchange, s.symbol, PRODUCT, "SELL", qty), mode);
        r.sellIds = leg.orderIds() == null ? "" : leg.orderIds();
        if (!leg.ok()) {
            finish(r, Phase.FAILED, "The sell order was not placed: " + leg.message() + ". No more trades today.");
            return;
        }
        if (!PremiumDropBroker.LIVE.equals(mode)) {
            r.sellPrice = leg.price() > 0 ? leg.price() : ltp;
            event(r, "Sold " + qty + " " + s.symbol + " at " + money(r.sellPrice) + (PremiumDropBroker.DRY_RUN.equals(mode) ? " (dry run)." : " (mock)."));
            protect(r);
            return;
        }
        event(r, "Sell order sent (" + r.sellIds + "). Waiting for the fill.");
        r.message = "Sell order sent, waiting for the fill.";
        save();
        confirmSell(r);
    }

    private void confirmSell(Run r) {
        PremiumDropBroker.Fill f;
        try {
            f = broker.fill(r.sellIds);
        } catch (RuntimeException e) {
            log.warn("Premium Drop: could not read the sell order: {}", e.getMessage());
            return;
        }
        if (f.pending()) {
            if (!r.slowFillNoted && System.currentTimeMillis() - r.enteredAt > 30_000) {
                r.slowFillNoted = true;
                event(r, "The sell order has not filled after 30 seconds. Still waiting; check it in Open orders.");
                save();
            }
            return;
        }
        if (!f.complete() || f.qty() <= 0) {
            finish(r, Phase.FAILED, "The sell order did not fill: " + f.message() + ". No more trades today.");
            return;
        }
        r.qty = f.qty();
        r.sellPrice = f.avg();
        event(r, "Sold " + r.qty + " " + r.sold().symbol + " at " + money(r.sellPrice) + ".");
        protect(r);
    }

    /** Puts the stop-loss in place right after the sell. */
    private void protect(Run r) {
        Side s = r.sold();
        Index ix = Index.valueOf(r.index);
        r.trigger = PremiumDrop.stopTrigger(s.marked);
        r.limit = PremiumDrop.stopLimit(r.trigger);
        r.phase = Phase.SOLD;
        if (PremiumDropBroker.LIVE.equals(r.mode)) {
            try {
                r.stopId = broker.placeStop(new OrderSpec(s.token, ix.optionsExchange, s.symbol, PRODUCT, "BUY", r.qty), r.trigger, r.limit);
                r.appStop = false;
                event(r, "Stop-loss order placed (" + r.stopId + "): buy " + r.qty + ", trigger " + money(r.trigger) + ", limit " + money(r.limit) + ".");
            } catch (RuntimeException e) {
                r.stopId = "";
                r.appStop = true;
                event(r, "Zerodha refused the stop-loss order (" + e.getMessage() + "). The app will buy back at market if the price reaches "
                        + money(r.trigger) + ". Keep the app running.");
            }
        } else {
            r.appStop = true;
            event(r, "Stop-loss set at " + money(r.trigger) + " (limit " + money(r.limit) + "), watched by the app.");
        }
        r.message = "Sold " + s.symbol + ". Stop-loss at " + money(r.trigger) + "; square-off at 15:14.";
        save();
    }

    /** While a position is open: watches the stop-loss, and notices a position closed outside the strategy. */
    private void guard(Run r) {
        Side s = r.sold();
        long nowMs = System.currentTimeMillis();
        boolean live = PremiumDropBroker.LIVE.equals(r.mode);

        if (live && !r.appStop && nowMs - r.lastStopCheck >= 2_000) {
            r.lastStopCheck = nowMs;
            PremiumDropBroker.Fill st;
            try {
                st = broker.stopState(r.stopId);
            } catch (RuntimeException e) {
                st = null;
                log.warn("Premium Drop: could not read the stop-loss order: {}", e.getMessage());
            }
            if (st != null && st.complete()) {
                r.exitIds = r.stopId;
                r.exitPrice = st.avg();
                finish(r, Phase.STOPPED_OUT, "Stop-loss hit: bought back " + st.qty() + " " + s.symbol + " at " + money(st.avg()) + ". Done for today.");
                return;
            }
            if (st != null && !st.pending()) {
                r.appStop = true;
                r.stopId = "";
                event(r, "The stop-loss order was cancelled or rejected outside the strategy (" + st.message()
                        + "). The app now watches the stop at " + money(r.trigger) + " itself.");
                save();
            }
        }

        if (r.appStop && PremiumDrop.stopHit(ltp(s.token), r.trigger)) {
            buyBack(r, Phase.STOPPED_OUT, "Stop-loss reached at " + money(ltp(s.token)));
            return;
        }

        // a loss limit or a manual exit may have closed the position; then there is nothing left to protect
        if (live && nowMs - r.enteredAt > 20_000 && nowMs - r.lastPositionCheck >= 5_000) {
            r.lastPositionCheck = nowMs;
            int held = broker.shortQty(s.symbol, PRODUCT, r.mode);
            r.flatReadings = held == 0 ? r.flatReadings + 1 : 0;
            if (r.flatReadings >= 2) {
                if (!r.appStop && !r.stopId.isBlank()) {
                    try {
                        broker.cancelStop(r.stopId);
                    } catch (RuntimeException e) {
                        log.warn("Premium Drop: could not cancel the stop-loss order: {}", e.getMessage());
                    }
                }
                finish(r, Phase.EXITED, s.symbol + " was closed outside the strategy. The stop-loss was cancelled. Done for today.");
            }
        }
    }

    /** Buys the short back at market: square-off, manual stop, or the app's own stop-loss. */
    private void buyBack(Run r, Phase end, String why) {
        r.exitEnd = end;
        r.exitWhy = why;
        Side s = r.sold();
        Index ix = Index.valueOf(r.index);
        boolean live = PremiumDropBroker.LIVE.equals(r.mode);
        int qty = r.qty;
        if (live && !r.appStop && !r.stopId.isBlank()) {
            try {
                broker.cancelStop(r.stopId);
                event(r, "Cancelled the stop-loss order " + r.stopId + ".");
            } catch (RuntimeException e) {
                event(r, "Could not cancel the stop-loss order " + r.stopId + ": " + e.getMessage());
            }
            PremiumDropBroker.Fill st = null;
            try {
                st = broker.stopState(r.stopId);
            } catch (RuntimeException e) {
                log.warn("Premium Drop: could not read the stop-loss order: {}", e.getMessage());
            }
            if (st != null && st.complete()) {
                r.exitIds = r.stopId;
                r.exitPrice = st.avg();
                finish(r, Phase.STOPPED_OUT, "Stop-loss hit: bought back " + st.qty() + " " + s.symbol + " at " + money(st.avg()) + ". Done for today.");
                return;
            }
            if (st != null && st.pending()) {
                r.message = "Waiting for the stop-loss order to be cancelled before buying back.";
                return; // try again on the next pass
            }
            r.stopId = "";
            r.appStop = true;
        }
        if (live) {
            int held = broker.shortQty(s.symbol, PRODUCT, r.mode);
            if (held == 0) {
                finish(r, end, why + ": " + s.symbol + " is already closed, nothing to buy back.");
                return;
            }
            if (held > 0) qty = Math.min(qty, held);
        }
        Leg leg = broker.send(new OrderSpec(s.token, ix.optionsExchange, s.symbol, PRODUCT, "BUY", qty), r.mode);
        if (!leg.ok()) {
            r.exitAttempts++;
            event(r, why + ": the buy-back order failed (" + leg.message() + ").");
            if (r.exitAttempts >= 3) {
                finish(r, Phase.FAILED, "Could not buy back " + s.symbol + " after 3 tries. CLOSE IT YOURSELF in Kite.");
            } else {
                r.message = "Buy-back failed, trying again.";
                save();
            }
            return;
        }
        r.exitIds = leg.orderIds() == null ? "" : leg.orderIds();
        r.exitPrice = leg.price() > 0 ? leg.price() : live ? 0 : ltp(s.token);
        String at = r.exitPrice > 0 ? " at " + money(r.exitPrice) : " at market (" + r.exitIds + ")";
        finish(r, end, why + ": bought back " + qty + " " + s.symbol + at + "."
                + (PremiumDropBroker.DRY_RUN.equals(r.mode) ? " (dry run, only logged)" : "") + " Done for today.");
    }

    private void finish(Run r, Phase end, String message) {
        r.phase = end;
        r.message = message;
        r.exitEnd = null;
        event(r, message);
        log.info("Premium Drop {}: {}", end, message);
        hot(List.of());
        save();
    }

    // ---------------------------------------------------------------- helpers

    private void rollDay() {
        LocalDate today = clock.today();
        if (run != null && !run.date.equals(today)) {
            if (run.phase == Phase.SOLD || run.phase == Phase.ENTERING) {
                log.warn("Premium Drop: yesterday's run ended in {}. Check {} yourself.", run.phase, run.sold() == null ? "" : run.sold().symbol);
            }
            run = null;
            hot(List.of());
            save();
        }
    }

    private void applySettings(String ix, String time, Integer l) {
        Index nextIndex = index;
        LocalTime nextStart = start;
        int nextLots = lots;
        if (ix != null && !ix.isBlank()) {
            nextIndex = Index.parse(ix);
            if (nextIndex != Index.NIFTY && nextIndex != Index.SENSEX) throw new Errors.BadRequest("Pick NIFTY or SENSEX.");
        }
        if (time != null && !time.isBlank()) {
            try {
                nextStart = LocalTime.parse(time.trim());
                PremiumDrop.validateStart(nextStart);
            } catch (DateTimeParseException e) {
                throw new Errors.BadRequest("Start time must look like 09:30.");
            } catch (IllegalArgumentException e) {
                throw new Errors.BadRequest(e.getMessage());
            }
        }
        if (l != null) {
            if (l < 1 || l > PremiumDrop.MAX_LOTS) throw new Errors.BadRequest("Lots must be between 1 and " + PremiumDrop.MAX_LOTS + ".");
            nextLots = l;
        }
        index = nextIndex;
        start = nextStart.withSecond(0).withNano(0);
        lots = nextLots;
    }

    private static PremiumDrop.Priced priced(Index ix, double strike, InstrumentService.Leg l, Map<String, QuoteService.Q> q) {
        QuoteService.Q quote = q.get(QuoteService.key(ix.optionsExchange, l.symbol()));
        return new PremiumDrop.Priced(strike, l.token(), l.symbol(), l.lotSize(), quote == null ? Double.NaN : quote.ltp());
    }

    private static Side side(String kind, PremiumDrop.Priced p) {
        if (p == null) return null;
        Side s = new Side();
        s.kind = kind;
        s.strike = p.strike();
        s.token = p.token();
        s.symbol = p.symbol();
        s.marked = p.ltp();
        s.level = PremiumDrop.entryLevel(p.ltp());
        return s;
    }

    private static List<Side> sides(Run r) {
        List<Side> out = new ArrayList<>(2);
        if (r.call != null) out.add(r.call);
        if (r.put != null) out.add(r.put);
        return out;
    }

    private double ltp(long token) {
        return ticker.freshLtp(token, Math.max(props.risk().staleTickMs(), 5_000));
    }

    /** Keeps the ticker subscribed to what the run is watching. Re-asserted every few seconds because a ticker restart forgets it. */
    private void subscribe(Run r) {
        List<Long> tokens = new ArrayList<>();
        if (r.phase == Phase.WATCHING) for (Side s : sides(r)) tokens.add(s.token);
        if (r.phase == Phase.SOLD || r.phase == Phase.ENTERING) tokens.add(r.sold().token);
        long now = System.currentTimeMillis();
        long[] next = tokens.stream().mapToLong(Long::longValue).toArray();
        if (!Arrays.equals(next, hotTokens) || now - lastSubscribeAt > 5_000) hot(tokens);
    }

    private void hot(List<Long> tokens) {
        long[] next = tokens.stream().mapToLong(Long::longValue).toArray();
        if (next.length == 0 && hotTokens.length == 0 && lastSubscribeAt != 0) return;
        hotTokens = next;
        lastSubscribeAt = System.currentTimeMillis();
        ticker.setSubscription(OWNER, new HashSet<>(tokens), false);
    }

    private static boolean weekday(LocalDate d) {
        return d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY;
    }

    private void event(Run r, String text) {
        r.events.addLast(new EventView(System.currentTimeMillis(), text));
        while (r.events.size() > MAX_EVENTS) r.events.removeFirst();
    }

    static String money(double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    private View buildView() {
        LocalDate today = clock.today();
        LocalTime now = clock.now().toLocalTime();
        boolean answered = today.equals(answerDate);
        boolean weekday = weekday(today);
        boolean ask = weekday && !answered && run == null && now.isBefore(PremiumDrop.WATCH_UNTIL) && session.isActive();
        Settings settings = new Settings(index.name(), start.toString(), lots, PRODUCT);
        Index shown = run != null ? Index.valueOf(run.index) : index;
        PremiumDrop.Range range = PremiumDrop.range(shown);

        String phase = run == null ? (answered && !runToday ? "OFF" : "IDLE") : run.phase.name();
        String message = run != null ? run.message
                : !weekday ? "The market is closed today."
                : answered && !runToday ? "Not running today."
                : now.isBefore(PremiumDrop.WATCH_UNTIL) ? "Not scheduled for today. Turn on Run today to schedule it."
                : "Too late to run today. It can run tomorrow.";

        List<SideView> sides = new ArrayList<>();
        TradeView trade = null;
        if (run != null) {
            for (Side s : sides(run)) {
                double ltp = ltp(s.token);
                Double l = Double.isFinite(ltp) ? ltp : null;
                Double move = l == null ? null : (l - s.marked) / s.marked * 100.0;
                String state = run.soldKind.equals(s.kind) ? "SOLD"
                        : !run.soldKind.isEmpty() ? "NOT_WATCHED"
                        : run.phase == Phase.WATCHING ? "WATCHING" : "ENDED";
                sides.add(new SideView(s.kind, s.strike, s.symbol, s.marked, s.level, l, move, state));
            }
            Side sold = run.sold();
            if (sold != null && (run.phase != Phase.FAILED || run.sellPrice > 0)) {
                double ltp = ltp(sold.token);
                Double l = Double.isFinite(ltp) ? ltp : null;
                Double pnl = null;
                if (run.sellPrice > 0) {
                    if (run.exitPrice > 0) pnl = (run.sellPrice - run.exitPrice) * run.qty;
                    else if (!run.phase.done() && l != null) pnl = (run.sellPrice - l) * run.qty;
                }
                trade = new TradeView(sold.kind, sold.symbol, run.qty, run.sellPrice, run.sellIds, run.trigger, run.limit,
                        run.stopId, run.appStop, l, pnl, run.exitPrice, run.exitIds);
            }
        }
        List<EventView> events = run == null ? List.of() : List.copyOf(run.events);
        return new View(settings, today.toString(), weekday, answered, answered && runToday, ask, phase, message, broker.mode(),
                run == null ? "" : run.mode, run == null ? "" : run.expiry, run == null ? 0 : run.lotSize,
                range.min(), range.max(), sides, trade, events,
                PremiumDrop.WATCH_UNTIL.toString(), PremiumDrop.SQUARE_OFF.toString(), System.currentTimeMillis(), session.isActive());
    }

    // ---------------------------------------------------------------- persistence

    private void load() {
        if (!Files.exists(file)) return;
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            p.load(in);
        } catch (IOException e) {
            log.warn("Ignoring unreadable {}: {}", file, e.getMessage());
            return;
        }
        try {
            index = Index.parse(p.getProperty("index", "NIFTY"));
            if (index != Index.NIFTY && index != Index.SENSEX) index = Index.NIFTY;
            start = LocalTime.parse(p.getProperty("start", PremiumDrop.DEFAULT_START.toString()));
            lots = Integer.parseInt(p.getProperty("lots", "1"));
            String ad = p.getProperty("answerDate", "");
            answerDate = ad.isBlank() ? null : LocalDate.parse(ad);
            runToday = Boolean.parseBoolean(p.getProperty("runToday", "false"));
        } catch (RuntimeException e) {
            log.warn("Ignoring bad settings in {}: {}", file, e.getMessage());
        }
        try {
            String date = p.getProperty("run.date", "");
            if (date.isBlank() || !LocalDate.parse(date).equals(clock.today())) return;
            Run r = new Run();
            r.date = LocalDate.parse(date);
            r.phase = Phase.valueOf(p.getProperty("run.phase"));
            r.message = p.getProperty("run.message", "");
            r.index = p.getProperty("run.index");
            r.start = LocalTime.parse(p.getProperty("run.start"));
            r.lots = Integer.parseInt(p.getProperty("run.lots"));
            r.mode = p.getProperty("run.mode", "");
            r.expiry = p.getProperty("run.expiry", "");
            r.lotSize = Integer.parseInt(p.getProperty("run.lotSize", "0"));
            r.call = loadSide(p, "run.call.");
            r.put = loadSide(p, "run.put.");
            r.soldKind = p.getProperty("run.soldKind", "");
            r.qty = Integer.parseInt(p.getProperty("run.qty", "0"));
            r.sellIds = p.getProperty("run.sellIds", "");
            r.sellPrice = Double.parseDouble(p.getProperty("run.sellPrice", "0"));
            r.enteredAt = Long.parseLong(p.getProperty("run.enteredAt", "0"));
            r.trigger = Double.parseDouble(p.getProperty("run.trigger", "0"));
            r.limit = Double.parseDouble(p.getProperty("run.limit", "0"));
            r.stopId = p.getProperty("run.stopId", "");
            r.appStop = Boolean.parseBoolean(p.getProperty("run.appStop", "false"));
            r.exitIds = p.getProperty("run.exitIds", "");
            r.exitPrice = Double.parseDouble(p.getProperty("run.exitPrice", "0"));
            String exitEnd = p.getProperty("run.exitEnd", "");
            r.exitEnd = exitEnd.isBlank() ? null : Phase.valueOf(exitEnd);
            r.exitWhy = p.getProperty("run.exitWhy", "");
            for (String line : p.getProperty("run.events", "").split("\n")) {
                int bar = line.indexOf('|');
                if (bar > 0) r.events.addLast(new EventView(Long.parseLong(line.substring(0, bar)), line.substring(bar + 1)));
            }
            if (r.phase == Phase.ENTERING && !PremiumDropBroker.LIVE.equals(r.mode)) {
                // a paper sell either completed or never happened; never send it again
                r.phase = Phase.FAILED;
                r.message = "The app stopped while selling. No more trades today.";
            }
            run = r;
            event(r, "App restarted; the run continues from " + r.phase + ".");
            log.info("Premium Drop restored today's run in phase {}", r.phase);
        } catch (RuntimeException e) {
            log.warn("Ignoring today's saved Premium Drop run in {}: {}", file, e.getMessage());
        }
    }

    private static Side loadSide(Properties p, String prefix) {
        String symbol = p.getProperty(prefix + "symbol", "");
        if (symbol.isBlank()) return null;
        Side s = new Side();
        s.kind = p.getProperty(prefix + "kind");
        s.strike = Double.parseDouble(p.getProperty(prefix + "strike"));
        s.token = Long.parseLong(p.getProperty(prefix + "token"));
        s.symbol = symbol;
        s.marked = Double.parseDouble(p.getProperty(prefix + "marked"));
        s.level = Double.parseDouble(p.getProperty(prefix + "level"));
        return s;
    }

    private void save() {
        Properties p = new Properties();
        p.setProperty("index", index.name());
        p.setProperty("start", start.toString());
        p.setProperty("lots", Integer.toString(lots));
        p.setProperty("answerDate", answerDate == null ? "" : answerDate.toString());
        p.setProperty("runToday", Boolean.toString(runToday));
        Run r = run;
        if (r != null) {
            p.setProperty("run.date", r.date.toString());
            p.setProperty("run.phase", r.phase.name());
            p.setProperty("run.message", r.message);
            p.setProperty("run.index", r.index);
            p.setProperty("run.start", r.start.toString());
            p.setProperty("run.lots", Integer.toString(r.lots));
            p.setProperty("run.mode", r.mode);
            p.setProperty("run.expiry", r.expiry);
            p.setProperty("run.lotSize", Integer.toString(r.lotSize));
            saveSide(p, "run.call.", r.call);
            saveSide(p, "run.put.", r.put);
            p.setProperty("run.soldKind", r.soldKind);
            p.setProperty("run.qty", Integer.toString(r.qty));
            p.setProperty("run.sellIds", r.sellIds);
            p.setProperty("run.sellPrice", Double.toString(r.sellPrice));
            p.setProperty("run.enteredAt", Long.toString(r.enteredAt));
            p.setProperty("run.trigger", Double.toString(r.trigger));
            p.setProperty("run.limit", Double.toString(r.limit));
            p.setProperty("run.stopId", r.stopId);
            p.setProperty("run.appStop", Boolean.toString(r.appStop));
            p.setProperty("run.exitIds", r.exitIds);
            p.setProperty("run.exitPrice", Double.toString(r.exitPrice));
            p.setProperty("run.exitEnd", r.exitEnd == null ? "" : r.exitEnd.name());
            p.setProperty("run.exitWhy", r.exitWhy);
            StringBuilder ev = new StringBuilder();
            for (EventView e : r.events) ev.append(e.at()).append('|').append(e.text().replace('\n', ' ')).append('\n');
            p.setProperty("run.events", ev.toString());
        }
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (OutputStream out = Files.newOutputStream(tmp)) {
                p.store(out, "Premium Drop settings and today's run");
            }
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            log.warn("Could not save {}: {}", file, e.getMessage());
        }
    }

    private static void saveSide(Properties p, String prefix, Side s) {
        if (s == null) return;
        p.setProperty(prefix + "kind", s.kind);
        p.setProperty(prefix + "strike", Double.toString(s.strike));
        p.setProperty(prefix + "token", Long.toString(s.token));
        p.setProperty(prefix + "symbol", s.symbol);
        p.setProperty(prefix + "marked", Double.toString(s.marked));
        p.setProperty(prefix + "level", Double.toString(s.level));
    }
}
