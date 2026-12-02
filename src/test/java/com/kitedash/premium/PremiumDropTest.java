package com.kitedash.premium;

import com.kitedash.market.Index;
import org.junit.jupiter.api.Test;

import java.time.LocalTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PremiumDropTest {
    private static PremiumDrop.Priced p(double strike, double ltp) {
        return new PremiumDrop.Priced(strike, (long) strike, "X" + (long) strike, 75, ltp);
    }

    @Test
    void ranges() {
        assertEquals(200, PremiumDrop.range(Index.NIFTY).min());
        assertEquals(220, PremiumDrop.range(Index.NIFTY).max());
        assertEquals(210, PremiumDrop.range(Index.NIFTY).mid());
        assertEquals(300, PremiumDrop.range(Index.SENSEX).min());
        assertEquals(350, PremiumDrop.range(Index.SENSEX).max());
        assertEquals(325, PremiumDrop.range(Index.SENSEX).mid());
        assertThrows(IllegalArgumentException.class, () -> PremiumDrop.range(Index.BANKNIFTY));
    }

    @Test
    void picksTheStrikeClosestToTheMiddle() {
        var range = PremiumDrop.range(Index.NIFTY);
        var picked = PremiumDrop.pick(List.of(p(24000, 260), p(24050, 218), p(24100, 207.5), p(24150, 199.95), p(24200, 150)), range);
        assertEquals(24100, picked.strike());
        // nothing in range
        assertNull(PremiumDrop.pick(List.of(p(24000, 260), p(24200, 150), p(24300, Double.NaN)), range));
        // edges count
        assertEquals(24000, PremiumDrop.pick(List.of(p(24000, 220)), range).strike());
        // a tie goes to the cheaper one
        assertEquals(24100, PremiumDrop.pick(List.of(p(24000, 215), p(24100, 205)), range).strike());
    }

    @Test
    void sensexPick() {
        var picked = PremiumDrop.pick(List.of(p(80000, 351), p(80100, 330), p(80200, 318)), PremiumDrop.range(Index.SENSEX));
        assertEquals(80100, picked.strike());
    }

    @Test
    void entryIsTenPercentBelowTheMark() {
        assertEquals(189.0, PremiumDrop.entryLevel(210));
        assertEquals(292.5, PremiumDrop.entryLevel(325));
        assertEquals(187.65, PremiumDrop.entryLevel(208.5)); // 187.65 on the 0.05 tick
        assertFalse(PremiumDrop.dropped(189.05, 189.0));
        assertTrue(PremiumDrop.dropped(189.0, 189.0));
        assertTrue(PremiumDrop.dropped(170, 189.0));
        assertFalse(PremiumDrop.dropped(Double.NaN, 189.0));
        assertFalse(PremiumDrop.dropped(0, 189.0));
    }

    @Test
    void stopLossAtTheMarkWithALimitAboveIt() {
        assertEquals(210.0, PremiumDrop.stopTrigger(210));
        assertEquals(210.35, PremiumDrop.stopTrigger(210.33));
        assertEquals(220.5, PremiumDrop.stopLimit(210.0));
        assertEquals(341.25, PremiumDrop.stopLimit(325.0));
        assertEquals(220.85, PremiumDrop.stopLimit(210.3)); // 220.815 rounded up to the tick
        assertTrue(PremiumDrop.stopHit(210, 210));
        assertFalse(PremiumDrop.stopHit(209.95, 210));
    }

    @Test
    void startTimeWindow() {
        assertDoesNotThrow(() -> PremiumDrop.validateStart(LocalTime.of(9, 30)));
        assertDoesNotThrow(() -> PremiumDrop.validateStart(LocalTime.of(9, 15)));
        assertDoesNotThrow(() -> PremiumDrop.validateStart(LocalTime.of(14, 29)));
        assertThrows(IllegalArgumentException.class, () -> PremiumDrop.validateStart(LocalTime.of(9, 14)));
        assertThrows(IllegalArgumentException.class, () -> PremiumDrop.validateStart(LocalTime.of(14, 30)));
    }
}
