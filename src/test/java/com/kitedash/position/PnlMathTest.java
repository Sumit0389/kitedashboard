package com.kitedash.position;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PnlMathTest {
    @Test
    void longPositionGainsWhenPriceRises() {
        // bought 2 at 100, price now 110
        assertEquals(20.0, PnlMath.pnl(0, 200, 2, 110, 1), 1e-9);
    }

    @Test
    void shortPositionGainsWhenPriceFalls() {
        // sold 3 at 100, price now 95
        assertEquals(15.0, PnlMath.pnl(300, 0, -3, 95, 1), 1e-9);
    }

    @Test
    void closedPositionIsRealisedProfitOnly() {
        assertEquals(50.0, PnlMath.pnl(150, 100, 0, 999, 1), 1e-9);
    }

    @Test
    void partiallyClosedPositionCombinesRealisedAndOpen() {
        // bought 4 at 100, sold 1 at 120, 3 still open at 110 -> 120 - 400 + 330 = 50
        assertEquals(50.0, PnlMath.pnl(120, 400, 3, 110, 1), 1e-9);
    }
}
