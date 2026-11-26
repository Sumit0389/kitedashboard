package com.kitedash.deploy;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RatioSpreadTest {
    private static final int LOT = 75;

    private static RatioSpread.Opt opt(double strike, double ltp) {
        return new RatioSpread.Opt(strike, (long) strike, "NIFTY" + (int) strike, "NFO", LOT, ltp, ltp - 0.5, ltp + 0.5);
    }

    private static final List<RatioSpread.Opt> CALLS = List.of(
            opt(23900, 160), opt(24000, 100), opt(24100, 70), opt(24200, 45), opt(24300, 25));

    private static final List<RatioSpread.Opt> PUTS = List.of(
            opt(23700, 22), opt(23800, 40), opt(23900, 62), opt(24000, 90), opt(24100, 140));

    @Test
    void buysNearSellsFar() {
        assertTrue(RatioSpread.followsRule(RatioSpread.Side.CALL, 24000, 24200, 24010));
        assertFalse(RatioSpread.followsRule(RatioSpread.Side.CALL, 24200, 24000, 24010), "call: the sell strike must be above the buy strike");
        assertTrue(RatioSpread.followsRule(RatioSpread.Side.PUT, 24000, 23800, 23990));
        assertFalse(RatioSpread.followsRule(RatioSpread.Side.PUT, 23800, 24000, 23990), "put: the sell strike must be below the buy strike");
        // right direction, but the sold strike is nearer the index than the bought one
        assertFalse(RatioSpread.followsRule(RatioSpread.Side.CALL, 23800, 24100, 24000));
    }

    @Test
    void creditCallSpreadMetrics() {
        var p = new RatioSpread.Params(RatioSpread.Side.CALL, RatioSpread.Type.CREDIT, 1, 2, 30, 50, 2);
        List<RatioSpread.Candidate> found = RatioSpread.search(CALLS, 24000, p, 10);
        RatioSpread.Candidate c = found.stream().filter(x -> x.buyStrike() == 24000 && x.sellStrike() == 24100).findFirst().orElseThrow();

        assertEquals(40, c.netPoints(), 1e-9);           // 2 x 70 - 100
        assertEquals(150, c.buyQty());                   // 1 x 2 lots x 75
        assertEquals(300, c.sellQty());                  // 2 x 2 lots x 75
        assertEquals(6000, c.netRupees(), 1e-9);         // 40 x 150
        assertEquals(21000, c.maxProfitRupees(), 1e-9);  // (100 width + 40) x 150
        assertEquals(24240, c.upperBreakeven(), 1e-9);   // 24100 + 140 / (2 - 1)
        assertNull(c.lowerBreakeven(), "a credit spread keeps the credit below the buy strike");
        assertEquals(38.5, c.netAtMarket(), 1e-9);       // 2 x 69.5 - 100.5
        for (RatioSpread.Candidate x : found) {
            assertTrue(x.netPoints() >= 30 && x.netPoints() <= 50);
            assertTrue(x.sellStrike() > x.buyStrike());
        }
    }

    @Test
    void debitCallSpreadHasTwoBreakevens() {
        var p = new RatioSpread.Params(RatioSpread.Side.CALL, RatioSpread.Type.DEBIT, 1, 2, 5, 15, 1);
        RatioSpread.Candidate c = RatioSpread.search(CALLS, 24000, p, 10).stream()
                .filter(x -> x.buyStrike() == 24000 && x.sellStrike() == 24200).findFirst().orElseThrow();
        assertEquals(-10, c.netPoints(), 1e-9);          // 2 x 45 - 100
        assertEquals(24010, c.lowerBreakeven(), 1e-9);   // 24000 + 10
        assertEquals(24390, c.upperBreakeven(), 1e-9);   // 24200 + (200 - 10)
    }

    @Test
    void putSideMirrors() {
        var p = new RatioSpread.Params(RatioSpread.Side.PUT, RatioSpread.Type.DEBIT, 1, 2, 5, 15, 1);
        RatioSpread.Candidate c = RatioSpread.search(PUTS, 24000, p, 10).stream()
                .filter(x -> x.buyStrike() == 24000 && x.sellStrike() == 23800).findFirst().orElseThrow();
        assertEquals(-10, c.netPoints(), 1e-9);          // 2 x 40 - 90
        assertEquals(23990, c.upperBreakeven(), 1e-9);   // 24000 - 10
        assertEquals(23610, c.lowerBreakeven(), 1e-9);   // 23800 - 190
        assertTrue(c.riskNote().contains("below 23610"));
    }

    @Test
    void twoToThreeHasOneNakedOptionPerSet() {
        var p = new RatioSpread.Params(RatioSpread.Side.CALL, RatioSpread.Type.CREDIT, 2, 3, 0, 100, 1);
        RatioSpread.Candidate c = RatioSpread.search(CALLS, 24000, p, 50).stream()
                .filter(x -> x.buyStrike() == 24000 && x.sellStrike() == 24100).findFirst().orElseThrow();
        assertEquals(10, c.netPoints(), 1e-9);           // 3 x 70 - 2 x 100
        assertEquals(150, c.buyQty());
        assertEquals(225, c.sellQty());
        assertEquals(24100 + 210, c.upperBreakeven(), 1e-9); // max profit 2 x 100 + 10, one naked call
    }

    @Test
    void resultsAreClosestToTheMiddleOfTheRange() {
        var p = new RatioSpread.Params(RatioSpread.Side.CALL, RatioSpread.Type.CREDIT, 1, 2, 0, 100, 1);
        List<RatioSpread.Candidate> found = RatioSpread.search(CALLS, 24000, p, 50);
        for (int i = 1; i < found.size(); i++) {
            assertTrue(Math.abs(found.get(i - 1).netPoints() - 50) <= Math.abs(found.get(i).netPoints() - 50) + 1e-9);
        }
    }

    @Test
    void rejectsBadParameters() {
        assertThrows(IllegalArgumentException.class, () -> RatioSpread.validate(
                new RatioSpread.Params(RatioSpread.Side.CALL, RatioSpread.Type.CREDIT, 2, 1, 0, 10, 1)));
        assertThrows(IllegalArgumentException.class, () -> RatioSpread.validate(
                new RatioSpread.Params(RatioSpread.Side.CALL, RatioSpread.Type.CREDIT, 1, 2, 10, 5, 1)));
        assertThrows(IllegalArgumentException.class, () -> RatioSpread.validate(
                new RatioSpread.Params(RatioSpread.Side.CALL, RatioSpread.Type.CREDIT, 1, 2, 0, 10, 0)));
    }
}
