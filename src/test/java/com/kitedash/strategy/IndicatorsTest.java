package com.kitedash.strategy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class IndicatorsTest {
    @Test
    void smaIsTheRollingAverage() {
        double[] r = Indicators.sma(new double[]{1, 2, 3, 4, 5}, 3);
        assertTrue(Double.isNaN(r[0]) && Double.isNaN(r[1]));
        assertEquals(2.0, r[2], 1e-12);
        assertEquals(3.0, r[3], 1e-12);
        assertEquals(4.0, r[4], 1e-12);
    }

    @Test
    void emaIsSeededWithTheSimpleAverage() {
        double[] r = Indicators.ema(new double[]{1, 2, 3, 4, 5}, 3);
        assertEquals(2.0, r[2], 1e-12);
        assertEquals(3.0, r[3], 1e-12);   // 4 * 0.5 + 2 * 0.5
        assertEquals(4.0, r[4], 1e-12);   // 5 * 0.5 + 3 * 0.5
    }

    @Test
    void rsiIsOneHundredWhenPriceOnlyRises() {
        double[] up = new double[30];
        for (int i = 0; i < up.length; i++) up[i] = 100 + i;
        assertEquals(100.0, Indicators.rsi(up, 14)[29], 1e-9);
    }

    @Test
    void highestPreviousExcludesTheCurrentBar() {
        double[] r = Indicators.highestPrev(new double[]{1, 5, 2, 3, 9}, 2);
        assertEquals(5.0, r[2], 1e-12);   // max of bars 0..1
        assertEquals(5.0, r[3], 1e-12);   // max of bars 1..2
        assertEquals(3.0, r[4], 1e-12);   // max of bars 2..3, the 9 is not yet visible
    }
}
