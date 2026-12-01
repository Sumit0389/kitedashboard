package com.kitedash.broker;

/**
 * The outcome of one order.
 * status: PLACED (sent to Kite), PARTIAL, FAILED, SKIPPED, DRY_RUN (only logged, nothing sent).
 * price is always 0 here: Kite reports the fill later.
 */
public record Leg(String symbol, String side, int qty, String status, String orderIds, double price, String message) {
    public boolean ok() {
        return "PLACED".equals(status) || "DRY_RUN".equals(status);
    }
}
