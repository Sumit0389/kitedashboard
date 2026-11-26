package com.kitedash.risk;

import com.kitedash.auth.KiteSession;
import com.kitedash.charges.ChargeService;
import com.kitedash.common.Errors;
import com.kitedash.common.Events;
import com.kitedash.common.MarketClock;
import com.kitedash.config.AppProperties;
import com.kitedash.position.PositionService;
import com.kitedash.ticker.TickerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Watches total P&L and closes every position once it falls to -maxLoss.
 *
 * Evaluation runs on every tick batch (microseconds, in memory), after every position refresh,
 * and once a second as a safety net in case the WebSocket goes quiet. The ARMED -> EXITING
 * transition is a compare-and-set, so the exit can only ever start once no matter how many threads notice the breach.
 */
@Service
public class RiskEngine {
    private static final Logger log = LoggerFactory.getLogger(RiskEngine.class);

    public enum Status { DISARMED, ARMED, EXITING, TRIGGERED }

    public record View(String status, double maxLoss, boolean dryRun, boolean includeCharges, boolean marketOpen,
                       boolean marketHoursOnly, long triggeredAt, ExitService.Report report) {}

    private final KiteSession session;
    private final PositionService positions;
    private final ChargeService charges;
    private final ExitService exits;
    private final RiskSettingsStore store;
    private final MarketClock market;
    private final AppProperties props;

    private final AtomicReference<Status> status = new AtomicReference<>(Status.DISARMED);
    private volatile double maxLoss;
    private volatile boolean dryRun;
    private volatile boolean includeCharges;
    private volatile long triggeredAt;
    private volatile ExitService.Report report;
    private volatile LocalDate armedOn;

    public RiskEngine(KiteSession session, PositionService positions, ChargeService charges, ExitService exits,
                      RiskSettingsStore store, MarketClock market, TickerService ticker, AppProperties props) {
        this.session = session;
        this.positions = positions;
        this.charges = charges;
        this.exits = exits;
        this.store = store;
        this.market = market;
        this.props = props;
        this.dryRun = props.risk().dryRun(); // always starts from the safe default, never from a saved value

        Optional<RiskSettingsStore.Saved> saved = store.load();
        saved.ifPresent(s -> {
            this.maxLoss = s.maxLoss();
            this.includeCharges = s.includeCharges();
            if (s.armed() && s.date().equals(market.today())) {
                status.set(Status.ARMED);
                armedOn = s.date();
            }
        });
        ticker.addTickListener(this::evaluate);
    }

    // ---------------------------------------------------------------- evaluation

    @EventListener
    public void onPositionsRefreshed(Events.PositionsRefreshed e) {
        evaluate();
    }

    @EventListener
    public void onSessionStarted(Events.SessionStarted e) {
        // an armed state left over from a previous day must not carry into a new trading day
        if (status.get() == Status.ARMED && !market.today().equals(armedOn)) status.set(Status.DISARMED);
    }

    @Scheduled(fixedDelay = 1000)
    void heartbeat() {
        evaluate();
    }

    void evaluate() {
        if (status.get() != Status.ARMED) return;
        if (!session.isActive()) return;
        if (props.risk().marketHoursOnly() && !market.isOpen()) return;

        PositionService.Totals t = positions.totals();
        if (t.openCount() == 0) return;
        double pnl = effectivePnl(t.pnl());
        if (pnl > -maxLoss) return;

        if (status.compareAndSet(Status.ARMED, Status.EXITING)) {
            log.warn("Max loss breached: P&L {} <= -{}. Closing all positions (dryRun={}).", pnl, maxLoss, dryRun);
            Thread.startVirtualThread(() -> runExit(pnl, "Max loss reached", Status.TRIGGERED));
        }
    }

    /** The figure compared with the limit: gross P&L, minus charges already paid and the cost of closing, if that option is on. */
    private double effectivePnl(double gross) {
        return includeCharges ? gross - charges.cachedTotal() : gross;
    }

    private void runExit(double pnl, String reason, Status after) {
        triggeredAt = System.currentTimeMillis();
        try {
            report = exits.exitAll(dryRun, pnl, reason);
        } catch (RuntimeException e) {
            log.error("Exit failed", e);
            report = new ExitService.Report(triggeredAt, pnl, dryRun, reason + " (failed: " + e.getMessage() + ")",
                    0, 0, 0, -1, java.util.List.of());
        } finally {
            status.set(after);
            persist();
        }
    }

    // ---------------------------------------------------------------- commands

    public synchronized View configure(Double newMaxLoss, Boolean armed, Boolean newDryRun, Boolean newIncludeCharges) {
        if (newMaxLoss != null && !(newMaxLoss > 0)) throw new Errors.BadRequest("Max loss must be greater than zero.");
        double effective = newMaxLoss != null ? newMaxLoss : maxLoss;
        if (Boolean.TRUE.equals(armed)) {
            if (effective <= 0) throw new Errors.BadRequest("Set a max loss before arming.");
            if (!session.isActive()) throw new Errors.NotLoggedIn();
        }
        if (status.get() == Status.EXITING) throw new Errors.Conflict("An exit is in progress. Wait for it to finish.");

        // the limit must be in place before ARMED becomes visible to the tick thread
        if (newMaxLoss != null) maxLoss = newMaxLoss;
        if (newDryRun != null) dryRun = newDryRun;
        if (newIncludeCharges != null) includeCharges = newIncludeCharges;

        if (armed != null) {
            Status target = armed ? Status.ARMED : Status.DISARMED;
            // atomic: never overwrite EXITING, which the tick thread may have just set
            Status previous = status.getAndUpdate(s -> s == Status.EXITING ? s : target);
            if (previous == Status.EXITING) throw new Errors.Conflict("An exit just started. Wait for it to finish.");
            if (armed) {
                report = null;
                armedOn = market.today();
            }
        }
        persist();
        evaluate(); // arming below the current loss exits immediately, by design
        return view();
    }

    /** The Exit all button. Works whether or not the engine is armed, and leaves the armed state as it was. */
    public View exitAllNow() {
        if (!session.isActive()) throw new Errors.NotLoggedIn();
        Status before = status.get();
        if (before == Status.EXITING || !status.compareAndSet(before, Status.EXITING)) {
            throw new Errors.Conflict("An exit is already in progress.");
        }
        double pnl = effectivePnl(positions.totals().pnl());
        Thread.startVirtualThread(() -> runExit(pnl, "Manual exit", before));
        return view();
    }

    public View view() {
        return new View(status.get().name(), maxLoss, dryRun, includeCharges, market.isOpen(), props.risk().marketHoursOnly(),
                triggeredAt, report);
    }

    private void persist() {
        store.save(maxLoss, status.get() == Status.ARMED, market.today(), includeCharges);
    }
}
