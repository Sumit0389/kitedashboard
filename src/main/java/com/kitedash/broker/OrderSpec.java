package com.kitedash.broker;

/** One MARKET order to send (or, in dry run, to log). side is BUY or SELL, qty is in units (lots times lot size). */
public record OrderSpec(long token, String exchange, String symbol, String product, String side, int qty) {
    public boolean buy() {
        return "BUY".equals(side);
    }
}
