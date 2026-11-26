package com.kitedash.strategy;

import java.util.Arrays;

/** Standard technical indicators. Every value at index i uses only data up to and including bar i. NaN means "not enough data yet". */
public final class Indicators {
    private Indicators() {}

    public static double[] closes(Bar[] b) { double[] x = new double[b.length]; for (int i = 0; i < b.length; i++) x[i] = b[i].close(); return x; }
    public static double[] highs(Bar[] b)  { double[] x = new double[b.length]; for (int i = 0; i < b.length; i++) x[i] = b[i].high(); return x; }
    public static double[] lows(Bar[] b)   { double[] x = new double[b.length]; for (int i = 0; i < b.length; i++) x[i] = b[i].low(); return x; }

    private static double[] nans(int n) {
        double[] x = new double[n];
        Arrays.fill(x, Double.NaN);
        return x;
    }

    public static double[] sma(double[] x, int n) {
        double[] out = nans(x.length);
        double sum = 0;
        for (int i = 0; i < x.length; i++) {
            sum += x[i];
            if (i >= n) sum -= x[i - n];
            if (i >= n - 1) out[i] = sum / n;
        }
        return out;
    }

    /** Exponential average, seeded with the simple average of the first n values. */
    public static double[] ema(double[] x, int n) {
        double[] out = nans(x.length);
        if (x.length < n) return out;
        double seed = 0;
        for (int i = 0; i < n; i++) seed += x[i];
        out[n - 1] = seed / n;
        double k = 2.0 / (n + 1);
        for (int i = n; i < x.length; i++) out[i] = x[i] * k + out[i - 1] * (1 - k);
        return out;
    }

    /** Wilder's RSI. */
    public static double[] rsi(double[] c, int n) {
        double[] out = nans(c.length);
        if (c.length <= n) return out;
        double gain = 0, loss = 0;
        for (int i = 1; i <= n; i++) {
            double d = c[i] - c[i - 1];
            if (d > 0) gain += d; else loss -= d;
        }
        gain /= n;
        loss /= n;
        out[n] = rsiValue(gain, loss);
        for (int i = n + 1; i < c.length; i++) {
            double d = c[i] - c[i - 1];
            gain = (gain * (n - 1) + Math.max(d, 0)) / n;
            loss = (loss * (n - 1) + Math.max(-d, 0)) / n;
            out[i] = rsiValue(gain, loss);
        }
        return out;
    }

    private static double rsiValue(double gain, double loss) {
        if (loss == 0) return gain == 0 ? 50 : 100;
        return 100 - 100 / (1 + gain / loss);
    }

    private static double trueRange(Bar[] b, int i) {
        double hl = b[i].high() - b[i].low();
        if (i == 0) return hl;
        double pc = b[i - 1].close();
        return Math.max(hl, Math.max(Math.abs(b[i].high() - pc), Math.abs(b[i].low() - pc)));
    }

    /** Wilder's average true range, in index points. */
    public static double[] atr(Bar[] b, int n) {
        double[] out = nans(b.length);
        if (b.length <= n) return out;
        double sum = 0;
        for (int i = 1; i <= n; i++) sum += trueRange(b, i);
        out[n] = sum / n;
        for (int i = n + 1; i < b.length; i++) out[i] = (out[i - 1] * (n - 1) + trueRange(b, i)) / n;
        return out;
    }

    public record Adx(double[] adx, double[] plusDi, double[] minusDi) {}

    /** Wilder's ADX with the two directional indicators. ADX measures trend strength, not direction. */
    public static Adx adx(Bar[] b, int n) {
        int len = b.length;
        double[] adx = nans(len), pdi = nans(len), mdi = nans(len);
        if (len < 2 * n + 1) return new Adx(adx, pdi, mdi);

        double smTr = 0, smP = 0, smM = 0;
        double[] dx = nans(len);
        for (int i = 1; i < len; i++) {
            double up = b[i].high() - b[i - 1].high();
            double down = b[i - 1].low() - b[i].low();
            double plus = up > down && up > 0 ? up : 0;
            double minus = down > up && down > 0 ? down : 0;
            double tr = trueRange(b, i);
            if (i <= n) {
                smTr += tr; smP += plus; smM += minus;
            } else {
                smTr = smTr - smTr / n + tr;
                smP = smP - smP / n + plus;
                smM = smM - smM / n + minus;
            }
            if (i >= n) {
                pdi[i] = 100 * smP / smTr;
                mdi[i] = 100 * smM / smTr;
                double s = pdi[i] + mdi[i];
                dx[i] = s == 0 ? 0 : 100 * Math.abs(pdi[i] - mdi[i]) / s;
            }
        }
        double first = 0;
        for (int i = n; i < 2 * n; i++) first += dx[i];
        adx[2 * n - 1] = first / n;
        for (int i = 2 * n; i < len; i++) adx[i] = (adx[i - 1] * (n - 1) + dx[i]) / n;
        return new Adx(adx, pdi, mdi);
    }

    /** Highest value of the previous n bars, not including the current one. */
    public static double[] highestPrev(double[] x, int n) {
        double[] out = nans(x.length);
        for (int i = n; i < x.length; i++) {
            double m = -Double.MAX_VALUE;
            for (int j = i - n; j < i; j++) m = Math.max(m, x[j]);
            out[i] = m;
        }
        return out;
    }

    /** Lowest value of the previous n bars, not including the current one. */
    public static double[] lowestPrev(double[] x, int n) {
        double[] out = nans(x.length);
        for (int i = n; i < x.length; i++) {
            double m = Double.MAX_VALUE;
            for (int j = i - n; j < i; j++) m = Math.min(m, x[j]);
            out[i] = m;
        }
        return out;
    }

    /** Annualised realised volatility in percent, from n daily log returns. */
    public static double[] realizedVol(double[] c, int n) {
        double[] out = nans(c.length);
        double[] r = new double[c.length];
        for (int i = 1; i < c.length; i++) r[i] = Math.log(c[i] / c[i - 1]);
        for (int i = n; i < c.length; i++) {
            double mean = 0;
            for (int j = i - n + 1; j <= i; j++) mean += r[j];
            mean /= n;
            double var = 0;
            for (int j = i - n + 1; j <= i; j++) var += (r[j] - mean) * (r[j] - mean);
            out[i] = Math.sqrt(var / (n - 1)) * Math.sqrt(252) * 100;
        }
        return out;
    }
}
