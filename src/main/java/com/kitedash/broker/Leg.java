package com.kitedash.broker;

/**
 * The outcome of one order.
 * status: PLACED (sent to Kite), PARTIAL, FAILED, FILLED (mock fill), REJECTED (mock, no price).
 * price is the mock fill price, or 0 for a live order (Kite reports the fill later).
 */
public record Leg(String symbol, String side, int qty, String status, String orderIds, double price, String message) {
    public boolean ok() {
        return "PLACED".equals(status) || "FILLED".equals(status);
    }
}
