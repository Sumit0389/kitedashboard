package com.kitedash.oi;

import com.kitedash.store.OiStore;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class OiAnalyzerTest {
    private static final LocalDate EXP = LocalDate.of(2026, 11, 26);

    private static OiStore.Row row(double strike, boolean call, long oi, double ltp) {
        return new OiStore.Row(EXP, strike, call, oi, ltp, 0);
    }

    @Test
    void totalsRatioAndLevels() {
        List<OiStore.Row> now = List.of(row(100, true, 1000, 10), row(100, false, 100, 5),
                row(110, true, 200, 3), row(110, false, 2000, 9));
        OiAnalyzer.Result r = OiAnalyzer.analyze(now, null, 105, 50, 5, "open");
        assertEquals(1200L, r.totals().callOi());
        assertEquals(2100L, r.totals().putOi());
        assertEquals(1.75, r.totals().pcr(), 1e-12);
        assertEquals(100.0, r.levels().resistance(), 1e-12);   // most call OI
        assertEquals(110.0, r.levels().support(), 1e-12);      // most put OI
        assertEquals(110.0, r.levels().maxPain(), 1e-12);      // payout to buyers is lowest at 110
        assertEquals("NEUTRAL", r.bias());                     // no baseline, no lean
    }

    @Test
    void putWritingIsBullishAndCallWritingIsBearish() {
        List<OiStore.Row> base = List.of(row(100, true, 1000, 50), row(100, false, 1000, 50));
        // puts: OI up, premium down = put writing. calls unchanged.
        List<OiStore.Row> putWriting = List.of(row(100, true, 1000, 50), row(100, false, 3000, 30));
        assertEquals("BULLISH", OiAnalyzer.analyze(putWriting, base, 100, 50, 5, "open").bias());
        // calls: OI up, premium down = call writing. puts unchanged.
        List<OiStore.Row> callWriting = List.of(row(100, true, 3000, 30), row(100, false, 1000, 50));
        assertEquals("BEARISH", OiAnalyzer.analyze(callWriting, base, 100, 50, 5, "open").bias());
    }

    @Test
    void classificationFollowsOiAndPremium() {
        assertEquals("call writing", OiAnalyzer.classify(true, 500, -10.0));
        assertEquals("call buying", OiAnalyzer.classify(true, 500, 10.0));
        assertEquals("put writing", OiAnalyzer.classify(false, 500, -10.0));
        assertEquals("short covering", OiAnalyzer.classify(false, -500, 10.0));
        assertEquals("long unwinding", OiAnalyzer.classify(true, -500, -10.0));
    }

    @Test
    void strikesOutsideTheRangeAreIgnored() {
        List<OiStore.Row> now = List.of(row(100, true, 10, 1), row(500, true, 99999, 1));
        assertEquals(10L, OiAnalyzer.analyze(now, null, 100, 5, 5, "open").totals().callOi());
    }

    @Test
    void emptyInputDoesNotThrow() {
        OiAnalyzer.Result r = OiAnalyzer.analyze(List.of(), null, 100, 5, 5, "open");
        assertTrue(r.strikes().isEmpty());
        assertNull(r.totals().pcr());
    }
}
