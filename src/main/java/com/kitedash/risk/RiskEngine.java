package com.kitedash.risk;

import com.kitedash.auth.KiteSession;
import com.kitedash.broker.MockBroker;
import com.kitedash.charges.ChargeService;
import com.kitedash.common.Errors;
import com.kitedash.common.Events;
import com.kitedash.common.MarketClock;
import com.kitedash.config.AppProperties;
import com.kitedash.position.PositionBook;
import com.kitedash.position.PositionService;
import com.kitedash.ticker.TickerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Two independent loss limits:
 * <ul>
 *   <li><b>Overall</b>: total P&L of every position. At -maxLoss everything is closed.</li>
 *   <li><b>Selected</b>: combined P&L of the positions ticked in the Positions tab. At -maxLoss only those are closed.</li>
 * </ul>
 * In dry run both limits watch the mock account and close mock positions; otherwise they watch the Kite account.
 *
 * Evaluation runs on every tick batch (microseconds, in memory), after every position refresh,
 * and once a second as a safety net in case the WebSocket goes quiet. Each ARMED -> EXITING transition is a
 * compare-and-set, so an exit can only ever start once no matter how many threads notice the breach.
 */
@Service
public class RiskEngine {
    private static final Logger log = LoggerFactory.getLogger(RiskEngine.class);

    public enum Status { DISARMED, ARMED, EXITING, TRIGGERED }

    /** The selected-positions limit, as shown on the dashboard. pnl and openCount cover the selected positions only. */
    public record SelectedView(String status, double maxLoss, long triggeredAt, List<String> keys, double pnl, int openCount) {}

    public record View(String status, double maxLoss, boolean dryRun, boolean includeCharges, boolean marketOpen,
                       boolean marketHoursOnly, long triggeredAt, ExitService.Report report, SelectedView selected) {}

    /** One limit's state machine. */
    private static final class Guard {
        final AtomicReference<Status> status = new AtomicReference<>(Status.DISARMED);
        volatile double maxLoss;
        volatile long triggeredAt;
        volatile LocalDate armedOn;

        boolean busy() {
            Status s = status.get();
            return s == Status.ARMED || s == Status.EXITING;
        }
    }

    private final KiteSession session;
    private final PositionService positions;
    private final MockBroker mock;
    private final ChargeService charges;
    private final ExitService exits;
    private final RiskSettingsStore store;
    private final MarketClock market;
    private final AppProperties props;

    private final Guard overall = new Guard();
    private final Guard selected = new Guard();
    private volatile Set<String> selection = Set.of();
    private volatile boolean dryRun;
    private volatile boolean includeCharges;
    private volatile ExitService.Report report;

    public RiskEngine(KiteSession session, PositionService positions, MockBroker mock, ChargeService charges, ExitService exits,
                      RiskSettingsStore store, MarketClock market, TickerService ticker, AppProperties props) {
        this.session = session;
        this.positions = positions;
        this.mock = mock;
        this.charges = charges;
        this.exits = exits;
        this.store = store;
        this.market = market;
        this.props = props;
        this.dryRun = props.risk().dryRun(); // always starts from the safe default, never from a saved value

        Optional<RiskSettingsStore.Saved> saved = store.load();
        saved.ifPresent(s -> {
            overall.maxLoss = s.maxLoss();
            selected.maxLoss = s.selMaxLoss();
            includeCharges = s.includeCharges();
            boolean sameBook = s.dryRunBook() == dryRun;
            if (sameBook) selection = s.selection(); // keys from the other account mean nothing here
            boolean today = s.date().equals(market.today());
            if (today && sameBook && s.armed()) {
                overall.status.set(Status.ARMED);
                overall.armedOn = s.date();
            }
            if (today && sameBook && s.selArmed() && !selection.isEmpty()) {
                selected.status.set(Status.ARMED);
                selected.armedOn = s.date();
            }
        });
        ticker.addTickListener(this::evaluate);
    }

    // ---------------------------------------------------------------- the watched account

    public boolean dryRun() {
        return dryRun;
    }

    /** The positions the limits watch and the dashboard shows: mock in dry run, Kite otherwise. */
    public PositionBook book() {
        return dryRun ? mock : positions;
    }

    /** The charges that go with the watched account. */
    public ChargeService.Summary chargesSummary() {
        return dryRun ? mock.charges() : charges.summary();
    }

    // ---------------------------------------------------------------- evaluation

    @EventListener
    public void onPositionsRefreshed(Events.PositionsRefreshed e) {
        evaluate();
    }

    @EventListener
    public void onSessionStarted(Events.SessionStarted e) {
        // an armed state left over from a previous day must not carry into a new trading day
        for (Guard g : List.of(overall, selected)) {
            if (g.status.get() == Status.ARMED && !market.today().equals(g.armedOn)) g.status.set(Status.DISARMED);
        }
    }

    @Scheduled(fixedDelay = 1000)
    void heartbeat() {
        evaluate();
    }

    void evaluate() {
        boolean overallArmed = overall.status.get() == Status.ARMED;
        boolean selectedArmed = selected.status.get() == Status.ARMED;
        if (!overallArmed && !selectedArmed) return;
        if (!session.isActive()) return;
        boolean mockBook = dryRun;
        // live limits respect market hours; the mock account can be tested at any time
        if (!mockBook && props.risk().marketHoursOnly() && !market.isOpen()) return;

        PositionBook book = mockBook ? mock : positions;
        if (overallArmed) {
            PositionService.Totals t = book.totals();
            check(overall, t.openCount(), effectivePnl(t.pnl()), null, "Max loss reached", mockBook);
        }
        if (selectedArmed) {
            Set<String> keys = selection;
            PositionService.Totals t = book.totals(keys);
            check(selected, t.openCount(), t.pnl(), keys, "Selected positions loss reached", mockBook);
        }
    }

    private void check(Guard g, int openCount, double pnl, Set<String> keys, String reason, boolean mockBook) {
        if (openCount == 0 || pnl > -g.maxLoss) return;
        if (g.status.compareAndSet(Status.ARMED, Status.EXITING)) {
            log.warn("{}: P&L {} <= -{}. Closing {} (dryRun={}).", reason, pnl, g.maxLoss,
                    keys == null ? "all positions" : keys.size() + " selected positions", mockBook);
            Thread.startVirtualThread(() -> runExit(g, mockBook, keys, pnl, reason, Status.TRIGGERED));
        }
    }

    /** The figure compared with the overall limit: gross P&L, minus charges paid and the cost of closing, if that option is on. */
    private double effectivePnl(double gross) {
        if (!includeCharges) return gross;
        return gross - (dryRun ? mock.chargesTotal() : charges.cachedTotal());
    }

    private void runExit(Guard g, boolean mockBook, Set<String> keys, double pnl, String reason, Status after) {
        g.triggeredAt = System.currentTimeMillis();
        try {
            report = exits.exit(mockBook, keys, pnl, reason);
        } catch (RuntimeException e) {
            log.error("Exit failed", e);
            report = new ExitService.Report(g.triggeredAt, pnl, mockBook, reason + " (failed: " + e.getMessage() + ")",
                    keys == null ? "ALL" : "SELECTED", 0, 0, 0, -1, List.of());
        } finally {
            g.status.set(after);
            persist();
        }
    }

    // ---------------------------------------------------------------- commands

    /** Every field is optional; only the ones given change. */
    public record Update(Double maxLoss, Boolean armed, Boolean dryRun, Boolean includeCharges,
                         Double selMaxLoss, Boolean selArmed, List<String> selection) {}

    public synchronized View configure(Update u) {
        if (u.maxLoss() != null && !(u.maxLoss() > 0)) throw new Errors.BadRequest("Max loss must be greater than zero.");
        if (u.selMaxLoss() != null && !(u.selMaxLoss() > 0)) throw new Errors.BadRequest("Selected-positions max loss must be greater than zero.");
        if (overall.status.get() == Status.EXITING || selected.status.get() == Status.EXITING) {
            throw new Errors.Conflict("An exit is in progress. Wait for it to finish.");
        }

        // switching accounts while a limit is armed would point it at different positions without warning
        boolean switching = u.dryRun() != null && u.dryRun() != dryRun;
        if (switching && (overall.busy() || selected.busy())) {
            throw new Errors.Conflict("Disarm both limits before switching between dry run and live orders.");
        }

        Set<String> newSelection = null;
        if (u.selection() != null) {
            if (selected.busy()) throw new Errors.Conflict("Disarm the selected-positions limit before changing the selection.");
            newSelection = Set.copyOf(new LinkedHashSet<>(u.selection()));
        }

        double overallLimit = u.maxLoss() != null ? u.maxLoss() : overall.maxLoss;
        double selectedLimit = u.selMaxLoss() != null ? u.selMaxLoss() : selected.maxLoss;
        Set<String> effectiveSelection = newSelection != null ? newSelection : switching ? Set.of() : selection;
        if (Boolean.TRUE.equals(u.armed())) {
            if (overallLimit <= 0) throw new Errors.BadRequest("Set a max loss before arming.");
            if (!session.isActive()) throw new Errors.NotLoggedIn();
        }
        if (Boolean.TRUE.equals(u.selArmed())) {
            if (selectedLimit <= 0) throw new Errors.BadRequest("Set a max loss for the selected positions before arming.");
            if (effectiveSelection.isEmpty()) throw new Errors.BadRequest("Tick at least one open position first.");
            if (!session.isActive()) throw new Errors.NotLoggedIn();
        }

        // limits and selection must be in place before ARMED becomes visible to the tick thread
        if (u.maxLoss() != null) overall.maxLoss = u.maxLoss();
        if (u.selMaxLoss() != null) selected.maxLoss = u.selMaxLoss();
        if (u.includeCharges() != null) includeCharges = u.includeCharges();
        if (switching) {
            dryRun = u.dryRun();
            report = null;
        }
        selection = effectiveSelection;

        arm(overall, u.armed());
        arm(selected, u.selArmed());
        persist();
        evaluate(); // arming below the current loss exits immediately, by design
        return view();
    }

    private void arm(Guard g, Boolean armed) {
        if (armed == null) return;
        Status target = armed ? Status.ARMED : Status.DISARMED;
        // atomic: never overwrite EXITING, which the tick thread may have just set
        Status previous = g.status.getAndUpdate(s -> s == Status.EXITING ? s : target);
        if (previous == Status.EXITING) throw new Errors.Conflict("An exit just started. Wait for it to finish.");
        if (armed) {
            report = null;
            g.armedOn = market.today();
        }
    }

    /** The Exit all button. Works whether or not the limit is armed, and leaves the armed state as it was. */
    public View exitAllNow() {
        return manualExit(overall, null, "Manual exit");
    }

    /** The Exit selected button. */
    public View exitSelectedNow() {
        Set<String> keys = selection;
        if (keys.isEmpty()) throw new Errors.BadRequest("Tick at least one open position first.");
        return manualExit(selected, keys, "Manual exit of selected");
    }

    private View manualExit(Guard g, Set<String> keys, String reason) {
        if (!session.isActive()) throw new Errors.NotLoggedIn();
        Status before = g.status.get();
        if (before == Status.EXITING || !g.status.compareAndSet(before, Status.EXITING)) {
            throw new Errors.Conflict("An exit is already in progress.");
        }
        boolean mockBook = dryRun;
        PositionBook book = book();
        double pnl = keys == null ? effectivePnl(book.totals().pnl()) : book.totals(keys).pnl();
        Thread.startVirtualThread(() -> runExit(g, mockBook, keys, pnl, reason, before));
        return view();
    }

    public View view() {
        Set<String> keys = selection;
        PositionService.Totals sel = keys.isEmpty() ? new PositionService.Totals(0, 0) : book().totals(keys);
        SelectedView sv = new SelectedView(selected.status.get().name(), selected.maxLoss, selected.triggeredAt,
                new ArrayList<>(keys), sel.pnl(), sel.openCount());
        return new View(overall.status.get().name(), overall.maxLoss, dryRun, includeCharges, market.isOpen(),
                props.risk().marketHoursOnly(), overall.triggeredAt, report, sv);
    }

    private void persist() {
        store.save(new RiskSettingsStore.Saved(overall.maxLoss, overall.status.get() == Status.ARMED, market.today(), includeCharges,
                selected.maxLoss, selected.status.get() == Status.ARMED, selection, dryRun));
    }
}
