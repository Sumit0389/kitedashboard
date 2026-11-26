package com.kitedash.oi;

import com.kitedash.auth.KiteSession;
import com.kitedash.capture.OiCaptureService;
import com.kitedash.common.Errors;
import com.kitedash.config.AppConfig;
import com.kitedash.config.AppProperties;
import com.kitedash.market.Index;
import com.kitedash.market.InstrumentService;
import com.kitedash.store.OiStore;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** On-demand open-interest analysis: one fresh snapshot, then everything is computed from stored data. */
@Service
public class OiAnalysisService {
    public enum Base {
        OPEN("market open"), MIN30("30 minutes ago"), MIN60("1 hour ago"), PREV_CLOSE("the previous close");

        final String label;
        Base(String label) { this.label = label; }

        static Base parse(String s) {
            try {
                return valueOf(s.trim().toUpperCase());
            } catch (RuntimeException e) {
                throw new Errors.BadRequest("Unknown comparison: " + s);
            }
        }
    }

    public record IndexOptions(String index, List<String> expiries, int snapshotsToday, long lastTs) {}

    public record Options(boolean captureEnabled, int intervalMinutes, boolean signedIn, List<IndexOptions> indices) {}

    public record TimelinePoint(long ts, long callOi, long putOi, Double pcr, double spot) {}

    public record Result(String index, String expiry, String baseLabel, Long baseTs, long nowTs, double spot, String bias,
                         OiAnalyzer.Totals totals, OiAnalyzer.Levels levels, List<OiAnalyzer.StrikeRow> strikes,
                         List<TimelinePoint> timeline, List<String> readout, List<String> notes, int snapshotsToday) {}

    private final KiteSession session;
    private final InstrumentService instruments;
    private final OiCaptureService capture;
    private final OiStore store;
    private final AppProperties props;

    public OiAnalysisService(KiteSession session, InstrumentService instruments, OiCaptureService capture, OiStore store, AppProperties props) {
        this.session = session;
        this.instruments = instruments;
        this.capture = capture;
        this.store = store;
        this.props = props;
    }

    public Options options() {
        List<IndexOptions> list = new ArrayList<>();
        for (Index ix : capture.configuredIndices()) {
            long last = 0;
            int today = 0;
            List<String> expiries = new ArrayList<>();
            try {
                Optional<Long> lastTs = store.lastTs(ix);
                if (lastTs.isPresent()) {
                    last = lastTs.get();
                    today = store.countSince(ix, dayStart(last));
                    store.expiriesAt(ix, last).forEach(d -> expiries.add(d.toString()));
                }
            } catch (RuntimeException e) {
                // no database yet: fall through to the instrument list
            }
            if (expiries.isEmpty()) {
                instruments.expiries(ix).stream().limit(props.capture().expiries()).forEach(d -> expiries.add(d.toString()));
            }
            list.add(new IndexOptions(ix.name(), expiries, today, last));
        }
        return new Options(props.capture().enabled(), props.capture().intervalMinutes(), session.isActive(), list);
    }

    public Result analyze(Index index, String expiryIso, Base base) {
        if (!capture.configuredIndices().contains(index)) {
            throw new Errors.BadRequest(index + " is not being captured. Add it to app.capture.indices and restart.");
        }
        List<String> notes = new ArrayList<>();

        // one fresh snapshot, so "now" really is now
        if (session.isActive() && instruments.ready()) {
            try {
                capture.captureNow(index);
            } catch (RuntimeException e) {
                notes.add("A fresh snapshot could not be taken (" + e.getMessage() + "), so the latest stored one is used.");
            }
        } else {
            notes.add("You are not signed in, so the latest stored snapshot is used.");
        }

        long nowTs = store.lastTs(index).orElseThrow(() ->
                new Errors.Conflict("No open interest has been captured yet. Leave the app running and signed in during market hours."));
        List<LocalDate> expiries = store.expiriesAt(index, nowTs);
        if (expiries.isEmpty()) throw new Errors.Conflict("The latest snapshot has no option data.");
        LocalDate expiry = expiries.get(0);
        if (expiryIso != null && !expiryIso.isBlank()) {
            try {
                expiry = LocalDate.parse(expiryIso);
            } catch (RuntimeException e) {
                throw new Errors.BadRequest("Expiry must look like 2026-11-26.");
            }
            if (!expiries.contains(expiry)) throw new Errors.BadRequest("Expiry " + expiry + " is not among the captured expiries.");
        }

        long dayStart = dayStart(nowTs);
        Optional<Long> baseTs = pickBase(index, base, nowTs, dayStart, notes);
        final LocalDate chosen = expiry;
        List<OiStore.Row> nowRows = store.rowsAt(index, chosen, nowTs);
        List<OiStore.Row> baseRows = baseTs.map(t -> store.rowsAt(index, chosen, t)).orElse(null);
        if (baseRows != null && baseRows.isEmpty()) {
            notes.add("The comparison snapshot has no data for this expiry, so no changes are shown.");
            baseRows = null;
            baseTs = Optional.empty();
        }
        double spot = store.spotAt(index, nowTs).orElseThrow(() -> new Errors.Conflict("Snapshot has no spot price."));

        OiAnalyzer.Result r = OiAnalyzer.analyze(nowRows, baseRows, spot, props.analysis().oiRangePercent(), 5, base.label);

        double range = props.analysis().oiRangePercent() / 100.0;
        List<TimelinePoint> timeline = store.timeline(index, expiry, dayStart, nowTs, spot * (1 - range), spot * (1 + range)).stream()
                .map(p -> new TimelinePoint(p.ts(), p.callOi(), p.putOi(), p.callOi() == 0 ? null : (double) p.putOi() / p.callOi(), p.spot()))
                .toList();

        notes.add(String.format("Strikes within %.0f%% of the current price are used. Open interest shows positions, not who holds them, so buying versus writing is inferred from the premium move and can be wrong.",
                props.analysis().oiRangePercent()));
        if (timeline.size() < 3) notes.add("Only " + timeline.size() + " snapshot(s) so far today, so the timeline is short. It fills in as the app keeps running.");

        return new Result(index.name(), expiry.toString(), base.label, baseTs.orElse(null), nowTs, spot, r.bias(),
                r.totals(), r.levels(), r.strikes(), timeline, r.readout(), notes, store.countSince(index, dayStart));
    }

    /** Open-interest lean from what is already stored today, without taking a new snapshot. Empty when there is not enough data. */
    public Optional<String> storedBias(Index index) {
        try {
            Optional<Long> nowTs = store.lastTs(index);
            if (nowTs.isEmpty()) return Optional.empty();
            List<LocalDate> expiries = store.expiriesAt(index, nowTs.get());
            if (expiries.isEmpty()) return Optional.empty();
            Optional<Long> baseTs = store.firstTsFrom(index, dayStart(nowTs.get())).filter(t -> !t.equals(nowTs.get()));
            Optional<Double> spot = store.spotAt(index, nowTs.get());
            if (baseTs.isEmpty() || spot.isEmpty()) return Optional.empty();
            OiAnalyzer.Result r = OiAnalyzer.analyze(store.rowsAt(index, expiries.get(0), nowTs.get()),
                    store.rowsAt(index, expiries.get(0), baseTs.get()), spot.get(), props.analysis().oiRangePercent(), 5, "market open");
            return Optional.of(r.bias());
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    private Optional<Long> pickBase(Index index, Base base, long nowTs, long dayStart, List<String> notes) {
        Optional<Long> picked;
        switch (base) {
            case PREV_CLOSE -> {
                picked = store.lastTsBefore(index, dayStart);
                if (picked.isEmpty()) notes.add("There is no snapshot from a previous day yet, so there is nothing to compare with.");
                return picked;
            }
            case MIN30, MIN60 -> {
                long minutes = base == Base.MIN30 ? 30 : 60;
                picked = store.lastTsAtOrBefore(index, nowTs - minutes * 60_000).filter(t -> t >= dayStart);
                if (picked.isPresent()) return picked;
                notes.add("Less than " + minutes + " minutes of data today, so the comparison starts from the first snapshot of the day.");
            }
            default -> { }
        }
        picked = store.firstTsFrom(index, dayStart).filter(t -> t != nowTs);
        if (picked.isEmpty()) notes.add("Only one snapshot exists for today, so there is nothing to compare with yet.");
        return picked;
    }

    private static long dayStart(long ts) {
        return Instant.ofEpochMilli(ts).atZone(AppConfig.IST).toLocalDate().atStartOfDay(AppConfig.IST).toInstant().toEpochMilli();
    }
}
