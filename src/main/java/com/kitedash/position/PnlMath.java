package com.kitedash.position;

/** Pure P&L arithmetic, kept separate so it can be unit tested without Kite. */
public final class PnlMath {
    private PnlMath() {}

    /**
     * Kite's definition of position P&L: realised cash flow plus the value of what is still open.
     * For a closed position (qty 0) this is just sell value minus buy value.
     */
    public static double pnl(double sellValue, double buyValue, int netQty, double ltp, double multiplier) {
        return sellValue - buyValue + netQty * ltp * multiplier;
    }
}
