package com.kitedash.strategy;

import com.kitedash.common.Num;
import com.kitedash.config.AppConfig;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Tests a grid of strategies on one index and ranks them for robustness rather than for hindsight luck:
 * rolling 12-month windows, agreement with neighbouring settings, and a walk-forward test on unseen months.
 */
public final class StrategyAnalyzer {
    private StrategyAnalyzer() {}

    public record Row(String name, String family, String mode, Double returnPct, Double cagrPct, Double maxDdPct, Double sharpe,
                      Double winRatePct, Double profitFactor, int trades, Double exposurePct, Double medianRollSharpe,
                      Double positiveWindowsPct, Double beatsHoldPct, Double score, String signal, String since,
                      Double regimeAnnReturnPct, Integer regimeBars) {}

    public record Benchmark(Double returnPct, Double cagrPct, Double maxDdPct, Double sharpe) {}

    public record Pick(String testFrom, String testTo, String name, Double trainSharpe, Double testReturnPct) {}

    public record WalkForward(int folds, String from, String to, Double oosReturnPct, Double oosCagrPct, Double oosMaxDdPct,
                              Double oosSharpe, Double bhReturnPct, Double bhCagrPct, Double bhMaxDdPct, List<Pick> picks) {}

    public record Result(String index, String timeframe, int bars, String from, String to, Benchmark buyHold, List<Row> top,
                         WalkForward walkForward, Regime.View regime, String regimeScope, List<String> advice, List<String> notes) {}

    private record Eval(Strategies.Candidate c, int k, Backtester.Perf perf, Backtester.Trades trades, double medSharpe,
                        double positivePct, double beatPct) {}

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /**
     * @param bars      candles of the chosen timeframe
     * @param daily     daily candles, used to read the current market regime
     * @param oiBias    BULLISH, BEARISH, NEUTRAL, or null when no open-interest data exists
     */
    public static Result analyze(String index, String timeframe, Bar[] bars, Bar[] daily, double costBps, String oiBias) {
        boolean hourly = "HOUR".equals(timeframe);
        double bpy = hourly ? 252.0 * 7 : 252.0;
        int n = bars.length;
        int warm = Math.min(Strategies.WARMUP, n / 3);
        if (n - warm < bpy * 1.5) {
            throw new IllegalArgumentException("Not enough " + (hourly ? "hourly" : "daily") + " history for " + index
                    + " (" + n + " candles). Try again after more data is available.");
        }
        double cost = costBps / 10_000.0;
        int minTrades = hourly ? 20 : 8;
        List<String> notes = new ArrayList<>();

        // ---- run every strategy once
        List<Strategies.Candidate> cands = Strategies.grid();
        Strategies.Ctx ctx = new Strategies.Ctx(bars);
        int m = cands.size();
        int[][] sig = new int[m][], pos = new int[m][];
        double[][] ret = new double[m][];
        for (int k = 0; k < m; k++) {
            sig[k] = cands.get(k).rule().signals(ctx);
            pos[k] = Backtester.positions(sig[k]);
            ret[k] = Backtester.returns(bars, pos[k], cost);
        }
        double[] bh = Backtester.buyAndHold(bars);

        // ---- rolling windows of about a year, stepping a quarter
        int w = (int) bpy, step = Math.max(1, w / 4);
        List<int[]> windows = new ArrayList<>();
        for (int s = warm; s + w <= n; s += step) windows.add(new int[]{s, s + w});
        if (windows.isEmpty()) windows.add(new int[]{warm, n});
        double[] bhWin = new double[windows.size()];
        for (int i = 0; i < windows.size(); i++) bhWin[i] = compound(bh, windows.get(i)[0], windows.get(i)[1]);

        List<Eval> evals = new ArrayList<>(m);
        Map<String, Double> medianByKey = new HashMap<>();
        for (int k = 0; k < m; k++) {
            double[] sh = new double[windows.size()];
            int positive = 0, beat = 0;
            for (int i = 0; i < windows.size(); i++) {
                int a = windows.get(i)[0], b = windows.get(i)[1];
                sh[i] = Backtester.sharpe(ret[k], a, b, bpy);
                double tot = compound(ret[k], a, b);
                if (tot > 0) positive++;
                if (tot > bhWin[i]) beat++;
            }
            double med = Backtester.median(sh);
            evals.add(new Eval(cands.get(k), k, Backtester.perf(ret[k], pos[k], warm, n, bpy),
                    Backtester.trades(bars, pos[k], warm, n, cost), med,
                    positive * 100.0 / windows.size(), beat * 100.0 / windows.size()));
            medianByKey.put(cands.get(k).key(), med);
        }

        // ---- rank: own rolling Sharpe blended with the average of neighbouring settings
        Map<Integer, Double> score = new HashMap<>();
        List<Eval> eligible = new ArrayList<>();
        for (Eval e : evals) {
            if (e.trades().count() < minTrades || Double.isNaN(e.medSharpe())) continue;
            double nb = neighbourMean(e.c(), medianByKey);
            score.put(e.k(), Double.isNaN(nb) ? 0.5 * e.medSharpe() : 0.5 * e.medSharpe() + 0.5 * nb);
            eligible.add(e);
        }
        eligible.sort(Comparator.comparingDouble((Eval e) -> score.get(e.k())).reversed());

        // ---- the regime we are in now, and how every strategy did in similar past conditions
        Optional<Regime.View> view = Regime.current(daily);
        double[] regimeSharpe = new double[m], regimeAnn = new double[m];
        int regimeBars = 0;
        String scope = null;
        if (view.isPresent()) {
            TreeMap<LocalDate, Regime.Label> byDate = new TreeMap<>();
            Regime.Label[] labels = Regime.labels(daily);
            for (int i = 0; i < daily.length; i++) if (labels[i] != null) byDate.put(dateOf(daily[i].ts()), labels[i]);

            boolean[] exact = new boolean[n], trendOnly = new boolean[n];
            int exactCount = 0, trendCount = 0;
            for (int i = warm; i < n; i++) {
                Map.Entry<LocalDate, Regime.Label> e = byDate.floorEntry(dateOf(bars[i].ts()).minusDays(1));
                if (e == null) continue;
                if (e.getValue().trend().equals(view.get().trend())) {
                    trendOnly[i] = true;
                    trendCount++;
                    if (e.getValue().vol().equals(view.get().vol())) { exact[i] = true; exactCount++; }
                }
            }
            int need = (int) (bpy / 2);
            boolean[] mask = null;
            if (exactCount >= need) { mask = exact; regimeBars = exactCount; scope = view.get().trend().toLowerCase() + ", " + view.get().vol().toLowerCase() + " volatility"; }
            else if (trendCount >= need) { mask = trendOnly; regimeBars = trendCount; scope = view.get().trend().toLowerCase(); }
            if (mask != null) {
                for (int k = 0; k < m; k++) {
                    double sum = 0, sq = 0;
                    int cnt = 0;
                    for (int i = warm; i < n; i++) if (mask[i]) { sum += ret[k][i]; sq += ret[k][i] * ret[k][i]; cnt++; }
                    double mean = sum / cnt, var = (sq - cnt * mean * mean) / Math.max(1, cnt - 1);
                    regimeAnn[k] = mean * bpy * 100;
                    regimeSharpe[k] = var <= 1e-18 ? 0 : mean / Math.sqrt(var) * Math.sqrt(bpy);
                }
            }
        }
        final boolean haveRegime = scope != null;

        Advice.Best best = null;
        if (haveRegime) {
            Eval top = null;
            for (Eval e : eligible) if (top == null || regimeSharpe[e.k()] > regimeSharpe[top.k()]) top = e;
            if (top != null) best = new Advice.Best(top.c().name(), top.c().mode(), regimeSharpe[top.k()], regimeAnn[top.k()], regimeBars, scope);
        }

        // ---- table rows: top ten, at most two per family and mode so the list is not ten copies of one idea
        List<Row> rows = new ArrayList<>();
        Map<String, Integer> perFamily = new HashMap<>();
        for (Eval e : eligible) {
            if (rows.size() == 10) break;
            String fam = e.c().family() + "|" + e.c().mode();
            if (perFamily.merge(fam, 1, Integer::sum) > 2) continue;
            rows.add(toRow(e, sig[e.k()], bars, hourly, score.get(e.k()), haveRegime ? regimeAnn[e.k()] : null, haveRegime ? regimeBars : null));
        }

        // ---- walk-forward: pick settings on 3 years, test on the next 6 months, roll forward
        WalkForward wf = walkForward(bars, cands, ret, pos, bh, warm, bpy, cost, hourly);
        if (wf == null) notes.add("There is not enough history for a walk-forward test.");

        Backtester.Perf holdPerf = Backtester.perf(bh, null, warm, n, bpy);
        Benchmark benchmark = new Benchmark(pct(holdPerf.totalReturn()), pct(holdPerf.cagr()), pct(holdPerf.maxDrawdown()), r2(holdPerf.sharpe()));

        notes.add(String.format("Signals are decided at the close and traded at the next open, with a cost of %.1f bps per side. The first %d candles are used only to warm up the indicators.", costBps, warm));
        notes.add("The return, drawdown, win-rate and trade columns are in-sample for the full history and look better than what can be expected. Ranking uses median Sharpe across rolling 12-month windows, blended with neighbouring settings, which punishes settings that only worked by luck.");
        notes.add("Backtests run on the index. Options add decay, implied-volatility changes and slippage that are not modelled.");
        if (!haveRegime) notes.add("Not enough daily history to compare against similar market conditions.");

        final Advice.Best bestPick = best;
        List<String> advice = view.map(v -> Advice.build(index, v, bestPick, wf, oiBias)).orElse(List.of());
        return new Result(index, timeframe, n, fmt(bars[warm].ts(), hourly), fmt(bars[n - 1].ts(), hourly), benchmark, rows, wf,
                view.orElse(null), scope, advice, notes);
    }

    // ---------------------------------------------------------------- walk-forward

    private static WalkForward walkForward(Bar[] bars, List<Strategies.Candidate> cands, double[][] ret, int[][] pos, double[] bh,
                                           int warm, double bpy, double cost, boolean hourly) {
        int n = bars.length, train = (int) (3 * bpy), test = (int) (bpy / 2), m = cands.size();
        int minTrain = hourly ? 10 : 4;
        List<Double> oos = new ArrayList<>(), hold = new ArrayList<>();
        List<Pick> picks = new ArrayList<>();
        int first = -1;

        for (int start = warm; start + train + test <= n; start += test) {
            int t0 = start, t1 = start + train, e1 = t1 + test;
            int bestK = -1;
            double bestSharpe = -Double.MAX_VALUE;
            for (int k = 0; k < m; k++) {
                if (Backtester.trades(bars, pos[k], t0, t1, cost).count() < minTrain) continue;
                double sh = Backtester.sharpe(ret[k], t0, t1, bpy);
                if (!Double.isNaN(sh) && sh > bestSharpe) { bestSharpe = sh; bestK = k; }
            }
            if (bestK < 0) continue;
            if (first < 0) first = t1;
            for (int i = t1; i < e1; i++) { oos.add(ret[bestK][i]); hold.add(bh[i]); }
            picks.add(new Pick(fmt(bars[t1].ts(), hourly), fmt(bars[e1 - 1].ts(), hourly), cands.get(bestK).name() + " (" + cands.get(bestK).mode().toLowerCase() + ")",
                    r2(bestSharpe), pct(compound(ret[bestK], t1, e1))));
        }
        if (picks.isEmpty()) return null;

        double[] o = oos.stream().mapToDouble(Double::doubleValue).toArray();
        double[] h = hold.stream().mapToDouble(Double::doubleValue).toArray();
        Backtester.Perf po = Backtester.perf(o, null, 0, o.length, bpy), ph = Backtester.perf(h, null, 0, h.length, bpy);
        List<Pick> shown = picks.size() > 12 ? picks.subList(picks.size() - 12, picks.size()) : picks;
        return new WalkForward(picks.size(), fmt(bars[first].ts(), hourly), fmt(bars[n - 1].ts(), hourly),
                pct(po.totalReturn()), pct(po.cagr()), pct(po.maxDrawdown()), r2(po.sharpe()),
                pct(ph.totalReturn()), pct(ph.cagr()), pct(ph.maxDrawdown()), List.copyOf(shown));
    }

    // ---------------------------------------------------------------- helpers

    private static double neighbourMean(Strategies.Candidate c, Map<String, Double> medianByKey) {
        double sum = 0;
        int count = 0;
        for (int da = -1; da <= 1; da++) {
            for (int db = -1; db <= 1; db++) {
                if (da == 0 && db == 0) continue;
                Double v = medianByKey.get(c.family() + "|" + c.mode() + "|" + (c.a() + da) + "|" + (c.b() + db));
                if (v != null && !Double.isNaN(v)) { sum += v; count++; }
            }
        }
        return count == 0 ? Double.NaN : sum / count;
    }

    private static Row toRow(Eval e, int[] sig, Bar[] bars, boolean hourly, double score, Double regimeAnn, Integer regimeBars) {
        int n = bars.length, last = sig[n - 1], j = n - 1;
        while (j > 0 && sig[j - 1] == last) j--;
        String signal = last > 0 ? "Long" : last < 0 ? "Short" : "Flat";
        Backtester.Perf p = e.perf();
        return new Row(e.c().name(), e.c().family(), e.c().mode(), pct(p.totalReturn()), pct(p.cagr()), pct(p.maxDrawdown()), r2(p.sharpe()),
                Double.isNaN(e.trades().winRate()) ? null : pct(e.trades().winRate()),
                Double.isInfinite(e.trades().profitFactor()) ? null : r2(e.trades().profitFactor()), e.trades().count(),
                pct(p.exposure()), r2(e.medSharpe()), r1(e.positivePct()), r1(e.beatPct()), r2(score), signal, fmt(bars[j].ts(), hourly),
                regimeAnn == null ? null : r1(regimeAnn), regimeBars);
    }

    static double compound(double[] r, int from, int to) {
        double eq = 1;
        for (int i = from; i < to; i++) eq *= 1 + r[i];
        return eq - 1;
    }

    private static LocalDate dateOf(long ts) {
        return Instant.ofEpochMilli(ts).atZone(AppConfig.IST).toLocalDate();
    }

    private static String fmt(long ts, boolean hourly) {
        ZonedDateTime z = Instant.ofEpochMilli(ts).atZone(AppConfig.IST);
        return (hourly ? HOUR : DAY).format(z);
    }

    private static Double pct(double fraction) { return Num.json(Math.round(fraction * 10_000) / 100.0); }
    private static Double r1(double v) { return Num.json(Math.round(v * 10) / 10.0); }
    private static Double r2(double v) { return Num.json(Math.round(v * 100) / 100.0); }
}
