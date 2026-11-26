package com.kitedash.strategy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BacktesterTest {
    /** Flat at 100, except bar 5 which opens at 100 and closes at 110. Later bars stay at 110. */
    private static Bar[] jumpAtBar5() {
        Bar[] b = new Bar[10];
        for (int i = 0; i < 10; i++) {
            double open = i < 5 ? 100 : i == 5 ? 100 : 110;
            double close = i < 5 ? 100 : 110;
            b[i] = new Bar(i * 86_400_000L, open, Math.max(open, close), Math.min(open, close), close, 0);
        }
        return b;
    }

    @Test
    void aSignalCannotProfitFromTheBarThatProducedIt() {
        Bar[] b = jumpAtBar5();
        int[] sig = new int[10];
        for (int i = 5; i < 10; i++) sig[i] = 1;            // long once bar 5 has closed: it knows about the jump
        double[] r = Backtester.returns(b, Backtester.positions(sig), 0);
        assertEquals(0.0, Backtester.compound(r), 1e-12);   // the 10% jump was already over
    }

    @Test
    void aSignalOneBarEarlierDoesCaptureTheJump() {
        Bar[] b = jumpAtBar5();
        int[] sig = new int[10];
        for (int i = 4; i < 10; i++) sig[i] = 1;            // long from the close of bar 4
        double[] r = Backtester.returns(b, Backtester.positions(sig), 0);
        assertEquals(0.10, Backtester.compound(r), 1e-9);
    }

    @Test
    void costIsChargedOnEntryAndExit() {
        Bar[] b = new Bar[6];
        for (int i = 0; i < 6; i++) b[i] = new Bar(i, 100, 100, 100, 100, 0);
        int[] sig = {0, 1, 1, 0, 0, 0};                      // in at bar 2, out at bar 4
        double[] r = Backtester.returns(b, Backtester.positions(sig), 0.001);
        assertEquals(-0.001, r[2], 1e-12);
        assertEquals(-0.001, r[4], 1e-12);
        assertEquals(0.0, r[3], 1e-12);
    }

    @Test
    void tradeStatisticsCountWinsAndLosses() {
        Bar[] b = new Bar[8];
        double[] open = {100, 100, 110, 110, 120, 100, 95, 90};
        for (int i = 0; i < 8; i++) b[i] = new Bar(i, open[i], open[i], open[i], open[i], 0);
        // trade 1: in at 100 (bar 1), out at 120 (bar 4) = win. trade 2: in at 100 (bar 5), out at 90 (bar 7) = loss
        int[] p = {0, 1, 1, 1, 0, 1, 1, 0};
        Backtester.Trades t = Backtester.trades(b, p, 0, 8, 0);
        assertEquals(2, t.count());
        assertEquals(0.5, t.winRate(), 1e-12);
    }

    @Test
    void sharpeOfAConstantSeriesIsZeroNotInfinite() {
        double[] r = new double[50];
        java.util.Arrays.fill(r, 0.001);
        assertEquals(0.0, Backtester.sharpe(r, 0, 50, 252), 1e-9);
    }
}
