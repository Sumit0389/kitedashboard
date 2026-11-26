package com.kitedash.common;

public final class Num {
    private Num() {}

    /** JSON cannot carry NaN or Infinity, so missing numbers are sent as null. */
    public static Double json(double v) {
        return Double.isNaN(v) || Double.isInfinite(v) ? null : v;
    }

    /** Rounds to paise. Prices from Kite are already at most 2 decimals; this only removes float noise. */
    public static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    public static double nz(Double v) {
        return v == null ? 0.0 : v;
    }
}
