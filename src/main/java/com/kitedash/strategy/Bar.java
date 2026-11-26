package com.kitedash.strategy;

/** One candle. ts is epoch millis of the candle's start. */
public record Bar(long ts, double open, double high, double low, double close, long volume) {}
