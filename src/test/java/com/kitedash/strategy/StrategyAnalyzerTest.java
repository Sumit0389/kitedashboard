package com.kitedash.strategy;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class StrategyAnalyzerTest {
    /** A synthetic market with alternating trending and choppy stretches. */
    static Bar[] synthetic(int n, long stepMillis, long seed) {
        Random rnd = new Random(seed);
        Bar[] b = new Bar[n];
        double px = 10_000;
        long ts = 1_400_000_000_000L;
        for (int i = 0; i < n; i++) {
            double drift = (i / 250) % 2 == 0 ? 0.0006 : -0.0002;
            double vol = (i / 400) % 2 == 0 ? 0.006 : 0.011;
            double open = px * (1 + rnd.nextGaussian() * vol * 0.3);
            double close = open * (1 + drift + rnd.nextGaussian() * vol);
            double high = Math.max(open, close) * (1 + Math.abs(rnd.nextGaussian()) * vol * 0.4);
            double low = Math.min(open, close) * (1 - Math.abs(rnd.nextGaussian()) * vol * 0.4);
            b[i] = new Bar(ts + i * stepMillis, open, high, low, close, 0);
            px = close;
        }
        return b;
    }

    @Test
    void dailyAnalysisProducesRankedRowsWalkForwardAndAdvice() {
        Bar[] daily = synthetic(2000, 86_400_000L, 42);
        long t0 = System.nanoTime();
        StrategyAnalyzer.Result r = StrategyAnalyzer.analyze("TEST", "DAY", daily, daily, 2, "BULLISH");
        long ms = (System.nanoTime() - t0) / 1_000_000;

        assertFalse(r.top().isEmpty());
        assertTrue(r.top().size() <= 10);
        assertNotNull(r.walkForward());
        assertTrue(r.walkForward().folds() >= 1);
        assertNotNull(r.regime());
        assertFalse(r.advice().isEmpty());
        for (StrategyAnalyzer.Row row : r.top()) {
            assertTrue(row.trades() >= 8);
            assertTrue(row.signal().equals("Long") || row.signal().equals("Short") || row.signal().equals("Flat"));
        }
        for (int i = 1; i < r.top().size(); i++) {
            assertTrue(r.top().get(i - 1).score() >= r.top().get(i).score());   // sorted by score
        }
        assertTrue(ms < 20_000, "analysis took " + ms + " ms");
        System.out.println("daily analysis: " + ms + " ms, top = " + r.top().get(0).name() + ", folds = " + r.walkForward().folds());
    }

    @Test
    void hourlyAnalysisAlsoRuns() {
        Bar[] hourly = synthetic(3500, 3_600_000L, 7);
        Bar[] daily = synthetic(1500, 86_400_000L, 8);
        StrategyAnalyzer.Result r = StrategyAnalyzer.analyze("TEST", "HOUR", hourly, daily, 2, null);
        assertFalse(r.top().isEmpty());
        assertEquals("HOUR", r.timeframe());
    }

    @Test
    void tooLittleHistoryIsRejectedWithAClearMessage() {
        Bar[] tiny = synthetic(150, 86_400_000L, 1);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> StrategyAnalyzer.analyze("TEST", "DAY", tiny, tiny, 2, null));
        assertTrue(e.getMessage().contains("Not enough"));
    }

    @Test
    void everySignalIsOnlyMinusOneZeroOrOne() {
        Strategies.Ctx ctx = new Strategies.Ctx(synthetic(600, 86_400_000L, 3));
        for (Strategies.Candidate c : Strategies.grid()) {
            for (int s : c.rule().signals(ctx)) assertTrue(s >= -1 && s <= 1);
        }
    }
}
