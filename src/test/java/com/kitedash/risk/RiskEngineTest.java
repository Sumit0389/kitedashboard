package com.kitedash.risk;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class RiskEngineTest {
    @Test
    void stopAndTargetTogether() {
        // max loss 500, book profit at 1000
        assertNull(RiskEngine.breached(0, 500, 1000));
        assertNull(RiskEngine.breached(-499.99, 500, 1000));
        assertNull(RiskEngine.breached(999.99, 500, 1000));
        assertEquals("LOSS", RiskEngine.breached(-500, 500, 1000));
        assertEquals("LOSS", RiskEngine.breached(-750, 500, 1000));
        assertEquals("PROFIT", RiskEngine.breached(1000, 500, 1000));
        assertEquals("PROFIT", RiskEngine.breached(1400, 500, 1000));
    }

    @Test
    void unsetSideNeverFires() {
        // target only: a loss of any size is ignored
        assertNull(RiskEngine.breached(-100_000, 0, 1000));
        assertEquals("PROFIT", RiskEngine.breached(1000, 0, 1000));
        // stop only: no profit exit, and a flat or small loss does not fire (0 is "not set", not "exit at 0")
        assertNull(RiskEngine.breached(100_000, 500, 0));
        assertNull(RiskEngine.breached(0, 0, 0));
        assertNull(RiskEngine.breached(-10, 0, 0));
        assertEquals("LOSS", RiskEngine.breached(-500, 500, 0));
    }
}
