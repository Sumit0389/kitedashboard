package com.kitedash.broker;

/** One MARKET order to send, live or mock. side is BUY or SELL, qty is in units (lots times lot size). */
public record OrderSpec(long token, String exchange, String symbol, String product, String side, int qty) {
    public boolean buy() {
        return "BUY".equals(side);
    }
}
