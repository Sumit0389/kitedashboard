package com.kitedash.strategy;

import java.time.Instant;
import java.util.Optional;

import com.kitedash.config.AppConfig;

/** Describes what kind of market it is: trend direction and strength, volatility, momentum, and the nearby levels. */
public final class Regime {
    private Regime() {}

    public record Label(String trend, String vol) {}

    public record View(String trend, String vol, String asOf, double close, double adx, double plusDi, double minusDi,
                       double rsi14, double sma20, double sma50, double sma200, double roc20Pct, double atr, double atrPct,
                       double volPercentile, double high20, double low20, double high50, double low50, double high252, double low252,
                       double stopLong, double stopShort, boolean stretched) {}

    private static final int VOL_LOOKBACK = 504;

    /** The regime at the close of every daily bar. Null while there is not enough history. */
    public static Label[] labels(Bar[] daily) {
        double[] c = Indicators.closes(daily);
        Indicators.Adx adx = Indicators.adx(daily, 14);
        double[] s50 = Indicators.sma(c, 50), s200 = Indicators.sma(c, 200), vol = Indicators.realizedVol(c, 20);
        Label[] out = new Label[daily.length];
        for (int i = 0; i < daily.length; i++) {
            if (Double.isNaN(adx.adx()[i]) || Double.isNaN(s200[i]) || Double.isNaN(vol[i])) continue;
            double pct = percentile(vol, i);
            if (Double.isNaN(pct)) continue;
            out[i] = new Label(trend(adx.adx()[i], c[i], s50[i], s200[i]), volLabel(pct));
        }
        return out;
    }

    public static Optional<View> current(Bar[] daily) {
        int n = daily.length;
        if (n < 260) return Optional.empty();
        int i = n - 1;
        double[] c = Indicators.closes(daily);
        Indicators.Adx adx = Indicators.adx(daily, 14);
        double[] s20 = Indicators.sma(c, 20), s50 = Indicators.sma(c, 50), s200 = Indicators.sma(c, 200);
        double[] rsi = Indicators.rsi(c, 14), atr = Indicators.atr(daily, 14), vol = Indicators.realizedVol(c, 20);
        double pct = percentile(vol, i);
        if (Double.isNaN(adx.adx()[i]) || Double.isNaN(s200[i]) || Double.isNaN(pct) || Double.isNaN(atr[i])) return Optional.empty();

        double px = c[i];
        boolean stretched = rsi[i] > 70 || rsi[i] < 30 || Math.abs(px - s20[i]) > 2 * atr[i];
        return Optional.of(new View(trend(adx.adx()[i], px, s50[i], s200[i]), volLabel(pct),
                Instant.ofEpochMilli(daily[i].ts()).atZone(AppConfig.IST).toLocalDate().toString(),
                px, adx.adx()[i], adx.plusDi()[i], adx.minusDi()[i], rsi[i], s20[i], s50[i], s200[i],
                (px / c[i - 20] - 1) * 100, atr[i], atr[i] / px * 100, pct,
                maxHigh(daily, 20), minLow(daily, 20), maxHigh(daily, 50), minLow(daily, 50), maxHigh(daily, 252), minLow(daily, 252),
                px - 2 * atr[i], px + 2 * atr[i], stretched));
    }

    static String trend(double adx, double close, double sma50, double sma200) {
        if (adx >= 20 && close > sma50 && sma50 > sma200) return "Uptrend";
        if (adx >= 20 && close < sma50 && sma50 < sma200) return "Downtrend";
        return "Range";
    }

    static String volLabel(double percentile) {
        return percentile < 33 ? "Low" : percentile > 66 ? "High" : "Normal";
    }

    /** Where today's volatility sits within the trailing two years of readings, 0 to 100. */
    static double percentile(double[] vol, int i) {
        int from = Math.max(0, i - VOL_LOOKBACK + 1);
        int count = 0, below = 0;
        for (int j = from; j <= i; j++) {
            if (Double.isNaN(vol[j])) continue;
            count++;
            if (vol[j] <= vol[i]) below++;
        }
        return count < 252 ? Double.NaN : below * 100.0 / count;
    }

    private static double maxHigh(Bar[] b, int n) {
        double m = -Double.MAX_VALUE;
        for (int i = Math.max(0, b.length - n); i < b.length; i++) m = Math.max(m, b[i].high());
        return m;
    }

    private static double minLow(Bar[] b, int n) {
        double m = Double.MAX_VALUE;
        for (int i = Math.max(0, b.length - n); i < b.length; i++) m = Math.min(m, b[i].low());
        return m;
    }
}
