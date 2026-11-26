package com.kitedash.strategy;

import com.kitedash.common.Errors;
import com.kitedash.config.AppProperties;
import com.kitedash.market.Index;
import com.kitedash.oi.OiAnalysisService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runs the strategy analysis only when asked. One run at a time, on its own virtual thread, with progress text the page can show.
 * The newest report for each timeframe is kept in memory.
 */
@Service
public class StrategyService {
    private static final Logger log = LoggerFactory.getLogger(StrategyService.class);

    public record Report(String timeframe, long generatedAt, List<StrategyAnalyzer.Result> indices, List<String> notes) {}

    public record State(String state, String message, String timeframe, long startedAt, long finishedAt, Report report) {}

    private final CandleService candles;
    private final OiAnalysisService oi;
    private final AppProperties props;

    private final Map<String, Report> reports = new ConcurrentHashMap<>();
    private volatile String state = "IDLE";
    private volatile String message = "";
    private volatile String timeframe = "";
    private volatile long startedAt, finishedAt;

    public StrategyService(CandleService candles, OiAnalysisService oi, AppProperties props) {
        this.candles = candles;
        this.oi = oi;
        this.props = props;
    }

    public synchronized State start(String tf) {
        String frame = parse(tf);
        if ("RUNNING".equals(state)) throw new Errors.Conflict("An analysis is already running.");
        state = "RUNNING";
        message = "Starting";
        timeframe = frame;
        startedAt = System.currentTimeMillis();
        finishedAt = 0;
        Thread.startVirtualThread(() -> run(frame));
        return get(frame);
    }

    public State get(String tf) {
        String frame = parse(tf);
        return new State(state, message, timeframe, startedAt, finishedAt, reports.get(frame));
    }

    private void run(String frame) {
        List<StrategyAnalyzer.Result> results = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        try {
            for (String name : props.analysis().strategyIndices()) {
                Index index;
                try {
                    index = Index.parse(name);
                } catch (Errors.BadRequest e) {
                    notes.add("Skipped unknown index '" + name + "'.");
                    continue;
                }
                try {
                    message = "Loading " + index + " daily candles";
                    CandleService.Loaded daily = candles.load(index, "DAY", props.analysis().dailyYears());
                    CandleService.Loaded main = daily;
                    if ("HOUR".equals(frame)) {
                        message = "Loading " + index + " hourly candles";
                        main = candles.load(index, "HOUR", props.analysis().hourlyYears());
                    }
                    if (!daily.note().isEmpty()) notes.add(index + ": " + daily.note());
                    if (main != daily && !main.note().isEmpty()) notes.add(index + ": " + main.note());

                    message = "Testing strategies on " + index;
                    String bias = oi.storedBias(index).orElse(null);
                    results.add(StrategyAnalyzer.analyze(index.name(), frame, main.bars(), daily.bars(), props.analysis().costBps(), bias));
                } catch (RuntimeException e) {
                    log.warn("Strategy analysis failed for {}: {}", index, e.getMessage());
                    notes.add(index + ": " + e.getMessage());
                }
            }
            if (results.isEmpty()) {
                message = notes.isEmpty() ? "Nothing to analyse." : String.join(" ", notes);
                state = "FAILED";
            } else {
                reports.put(frame, new Report(frame, System.currentTimeMillis(), List.copyOf(results), List.copyOf(notes)));
                message = "Done";
                state = "DONE";
            }
        } catch (RuntimeException e) {
            log.error("Strategy analysis crashed", e);
            message = "Unexpected error: " + e.getMessage();
            state = "FAILED";
        } finally {
            finishedAt = System.currentTimeMillis();
        }
    }

    private static String parse(String tf) {
        String t = tf == null ? "DAY" : tf.trim().toUpperCase();
        if (!t.equals("DAY") && !t.equals("HOUR")) throw new Errors.BadRequest("Timeframe must be DAY or HOUR.");
        return t;
    }
}
