package com.kitedash.strategy;

import java.util.Arrays;

/**
 * Backtest arithmetic with no look-ahead.
 *
 * A signal is decided at a bar's close. The position it asks for is held from the NEXT bar's open,
 * so a strategy can never profit from the bar that produced its signal. Costs are charged on every change of position.
 */
public final class Backtester {
    private Backtester() {}

    /** position[i] is what is held during bar i: the signal from the previous bar's close. */
    public static int[] positions(int[] signals) {
        int[] p = new int[signals.length];
        for (int i = 1; i < p.length; i++) p[i] = signals[i - 1];
        return p;
    }

    /**
     * Return of each bar. The old position earns the overnight gap up to the open, the new position earns the rest of the bar,
     * and every unit of position change pays the cost (a fraction, for example 0.0002 for 2 bps).
     */
    public static double[] returns(Bar[] b, int[] p, double cost) {
        double[] r = new double[b.length];
        for (int i = 1; i < b.length; i++) {
            double gap = b[i].open() / b[i - 1].close() - 1;
            double body = b[i].close() / b[i].open() - 1;
            r[i] = p[i - 1] * gap + p[i] * body - Math.abs(p[i] - p[i - 1]) * cost;
        }
        return r;
    }

    public static double[] buyAndHold(Bar[] b) {
        double[] r = new double[b.length];
        for (int i = 1; i < b.length; i++) r[i] = b[i].close() / b[i - 1].close() - 1;
        return r;
    }

    public record Trades(int count, double winRate, double profitFactor) {}

    /** Trade-by-trade statistics over bars [from, to). Entry and exit are at the open of the bar where the position changes. */
    public static Trades trades(Bar[] b, int[] p, int from, int to, double cost) {
        int dir = 0, count = 0, wins = 0;
        double entry = 0, grossWin = 0, grossLoss = 0;
        for (int i = from; i < to; i++) {
            if (p[i] == dir) continue;
            if (dir != 0) {
                double t = dir * (b[i].open() / entry - 1) - 2 * cost;
                count++;
                if (t > 0) { wins++; grossWin += t; } else grossLoss -= t;
            }
            dir = p[i];
            entry = dir != 0 ? b[i].open() : 0;
        }
        if (dir != 0 && to > from) {
            double t = dir * (b[to - 1].close() / entry - 1) - 2 * cost;
            count++;
            if (t > 0) { wins++; grossWin += t; } else grossLoss -= t;
        }
        double pf = grossLoss == 0 ? (grossWin > 0 ? Double.POSITIVE_INFINITY : Double.NaN) : grossWin / grossLoss;
        return new Trades(count, count == 0 ? Double.NaN : (double) wins / count, pf);
    }

    public record Perf(double totalReturn, double cagr, double maxDrawdown, double sharpe, double exposure) {}

    /** Performance of a return series over [from, to). p may be null when exposure does not matter. */
    public static Perf perf(double[] ret, int[] p, int from, int to, double barsPerYear) {
        int n = to - from;
        if (n < 2) return new Perf(Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN);
        double equity = 1, peak = 1, maxDd = 0, sum = 0, sumSq = 0;
        int held = 0;
        for (int i = from; i < to; i++) {
            equity *= 1 + ret[i];
            peak = Math.max(peak, equity);
            maxDd = Math.min(maxDd, equity / peak - 1);
            sum += ret[i];
            sumSq += ret[i] * ret[i];
            if (p != null && p[i] != 0) held++;
        }
        double years = n / barsPerYear;
        double total = equity - 1;
        double cagr = equity > 0 && years > 0 ? Math.pow(equity, 1 / years) - 1 : Double.NaN;
        return new Perf(total, cagr, maxDd, sharpe(sum, sumSq, n, barsPerYear), p == null ? Double.NaN : (double) held / n);
    }

    public static double sharpe(double[] ret, int from, int to, double barsPerYear) {
        double sum = 0, sumSq = 0;
        for (int i = from; i < to; i++) { sum += ret[i]; sumSq += ret[i] * ret[i]; }
        return sharpe(sum, sumSq, to - from, barsPerYear);
    }

    private static double sharpe(double sum, double sumSq, int n, double barsPerYear) {
        if (n < 2) return Double.NaN;
        double mean = sum / n;
        double var = (sumSq - n * mean * mean) / (n - 1);
        if (var <= 1e-18) return 0;
        return mean / Math.sqrt(var) * Math.sqrt(barsPerYear);
    }

    /** Total compounded return of a series. */
    public static double compound(double[] r) {
        double eq = 1;
        for (double x : r) eq *= 1 + x;
        return eq - 1;
    }

    public static double median(double[] x) {
        if (x.length == 0) return Double.NaN;
        double[] s = x.clone();
        Arrays.sort(s);
        return s.length % 2 == 1 ? s[s.length / 2] : (s[s.length / 2 - 1] + s[s.length / 2]) / 2;
    }
}
