package com.kitedash.common;

public final class Num {
    private Num() {}

    /** JSON cannot carry NaN or Infinity, so missing numbers are sent as null. */
    public static Double json(double v) {
        return Double.isNaN(v) || Double.isInfinite(v) ? null : v;
    }

    public static double nz(Double v) {
        return v == null ? 0.0 : v;
    }
}
