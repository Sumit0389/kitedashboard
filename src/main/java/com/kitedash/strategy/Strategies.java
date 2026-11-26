package com.kitedash.strategy;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The strategy grid. A rule turns candles into a signal per bar: +1 long, 0 flat, -1 short,
 * decided at that bar's close. The backtester then acts on it at the next bar's open.
 */
public final class Strategies {
    private Strategies() {}

    public static final int[] FAST = {5, 8, 10, 13, 20, 21, 34, 50};
    public static final int[] SLOW = {20, 30, 50, 100, 150, 200};
    public static final int[] MA_LEN = {20, 30, 50, 100, 150, 200};
    public static final int[] BREAKOUT = {10, 20, 30, 55, 100};
    public static final int[] RSI_LEN = {2, 3, 5, 14};
    public static final int[][] RSI_BANDS = {{10, 90}, {20, 80}, {30, 70}};

    /** Longest lookback in the grid. Metrics start after this many bars so every strategy is fully warmed up. */
    public static final int WARMUP = 200;

    @FunctionalInterface
    public interface Rule {
        int[] signals(Ctx ctx);
    }

    /** Candles plus a cache, so each moving average is computed once however many strategies use it. */
    public static final class Ctx {
        public final Bar[] bars;
        public final double[] close, high, low;
        private final Map<String, double[]> cache = new HashMap<>();

        public Ctx(Bar[] bars) {
            this.bars = bars;
            this.close = Indicators.closes(bars);
            this.high = Indicators.highs(bars);
            this.low = Indicators.lows(bars);
        }

        double[] sma(int n)  { return cache.computeIfAbsent("sma" + n, k -> Indicators.sma(close, n)); }
        double[] ema(int n)  { return cache.computeIfAbsent("ema" + n, k -> Indicators.ema(close, n)); }
        double[] rsi(int n)  { return cache.computeIfAbsent("rsi" + n, k -> Indicators.rsi(close, n)); }
        double[] hh(int n)   { return cache.computeIfAbsent("hh" + n, k -> Indicators.highestPrev(close, n)); }
        double[] ll(int n)   { return cache.computeIfAbsent("ll" + n, k -> Indicators.lowestPrev(close, n)); }
    }

    /**
     * @param key    family, mode and grid position, used to find a strategy's neighbours
     * @param a      grid position of the first parameter
     * @param b      grid position of the second parameter
     */
    public record Candidate(String key, String name, String family, String mode, int a, int b, Rule rule) {}

    public static List<Candidate> grid() {
        List<Candidate> out = new ArrayList<>();
        for (boolean shorts : new boolean[]{false, true}) {
            String mode = shorts ? "Long & short" : "Long only";

            for (boolean ema : new boolean[]{false, true}) {
                String family = ema ? "EMA crossover" : "SMA crossover";
                for (int a = 0; a < FAST.length; a++) {
                    for (int b = 0; b < SLOW.length; b++) {
                        int fast = FAST[a], slow = SLOW[b];
                        if (fast >= slow) continue;
                        out.add(new Candidate(family + "|" + mode + "|" + a + "|" + b, (ema ? "EMA " : "SMA ") + fast + "/" + slow,
                                family, mode, a, b, ctx -> crossover(ctx, ema, fast, slow, shorts)));
                    }
                }
                String pf = ema ? "Price vs EMA" : "Price vs SMA";
                for (int a = 0; a < MA_LEN.length; a++) {
                    int n = MA_LEN[a];
                    out.add(new Candidate(pf + "|" + mode + "|" + a + "|0", "Price vs " + (ema ? "EMA " : "SMA ") + n,
                            pf, mode, a, 0, ctx -> priceVsMa(ctx, ema, n, shorts)));
                }
            }

            for (int a = 0; a < BREAKOUT.length; a++) {
                int n = BREAKOUT[a];
                out.add(new Candidate("Breakout|" + mode + "|" + a + "|0", "Breakout " + n, "Breakout", mode, a, 0,
                        ctx -> breakout(ctx, n, shorts)));
            }

            for (int a = 0; a < RSI_LEN.length; a++) {
                for (int b = 0; b < RSI_BANDS.length; b++) {
                    int len = RSI_LEN[a], lo = RSI_BANDS[b][0], hi = RSI_BANDS[b][1];
                    out.add(new Candidate("RSI reversal|" + mode + "|" + a + "|" + b, "RSI(" + len + ") " + lo + "/" + hi,
                            "RSI reversal", mode, a, b, ctx -> rsiReversal(ctx, len, lo, hi, shorts)));
                }
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- rules

    static int[] crossover(Ctx c, boolean ema, int fastN, int slowN, boolean shorts) {
        double[] fast = ema ? c.ema(fastN) : c.sma(fastN);
        double[] slow = ema ? c.ema(slowN) : c.sma(slowN);
        int[] sig = new int[c.close.length];
        for (int i = 0; i < sig.length; i++) {
            if (Double.isNaN(fast[i]) || Double.isNaN(slow[i])) continue;
            sig[i] = fast[i] > slow[i] ? 1 : fast[i] < slow[i] ? (shorts ? -1 : 0) : (i > 0 ? sig[i - 1] : 0);
        }
        return sig;
    }

    static int[] priceVsMa(Ctx c, boolean ema, int n, boolean shorts) {
        double[] ma = ema ? c.ema(n) : c.sma(n);
        int[] sig = new int[c.close.length];
        for (int i = 0; i < sig.length; i++) {
            if (Double.isNaN(ma[i])) continue;
            sig[i] = c.close[i] > ma[i] ? 1 : c.close[i] < ma[i] ? (shorts ? -1 : 0) : (i > 0 ? sig[i - 1] : 0);
        }
        return sig;
    }

    /** Enter on a new n-bar high, leave when price falls below the lowest low of half that window. */
    static int[] breakout(Ctx c, int n, boolean shorts) {
        double[] hiN = c.hh(n), loN = c.ll(n), hiHalf = c.hh(Math.max(2, n / 2)), loHalf = c.ll(Math.max(2, n / 2));
        int[] sig = new int[c.close.length];
        int state = 0;
        for (int i = 0; i < sig.length; i++) {
            if (Double.isNaN(hiN[i]) || Double.isNaN(loN[i])) continue;
            double px = c.close[i];
            if (state <= 0 && px > hiN[i]) state = 1;
            else if (state >= 0 && shorts && px < loN[i]) state = -1;
            else if (state == 1 && px < loHalf[i]) state = 0;
            else if (state == -1 && px > hiHalf[i]) state = 0;
            sig[i] = state;
        }
        return sig;
    }

    /** Buy when RSI is washed out, leave when it recovers to 50. The short side mirrors it. */
    static int[] rsiReversal(Ctx c, int len, int lo, int hi, boolean shorts) {
        double[] rsi = c.rsi(len);
        int[] sig = new int[c.close.length];
        int state = 0;
        for (int i = 0; i < sig.length; i++) {
            if (Double.isNaN(rsi[i])) continue;
            if (rsi[i] < lo) state = 1;
            else if (shorts && rsi[i] > hi) state = -1;
            else if (state == 1 && rsi[i] > 50) state = 0;
            else if (state == -1 && rsi[i] < 50) state = 0;
            sig[i] = state;
        }
        return sig;
    }
}
