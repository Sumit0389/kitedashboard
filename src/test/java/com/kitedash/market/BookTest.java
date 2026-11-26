package com.kitedash.market;

import org.junit.jupiter.api.Test;

import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BookTest {
    private static InstrumentService.Book book(double... prices) {
        TreeMap<Double, InstrumentService.Strike> m = new TreeMap<>();
        for (double p : prices) {
            m.put(p, new InstrumentService.Strike(p,
                    new InstrumentService.Leg((long) p * 10, "C" + p, 75),
                    new InstrumentService.Leg((long) p * 10 + 1, "P" + p, 75)));
        }
        return new InstrumentService.Book(m);
    }

    @Test
    void picksTheClosestStrike() {
        InstrumentService.Book b = book(24000, 24050, 24100, 24150);
        assertEquals(1, b.nearest(24060));
        assertEquals(2, b.nearest(24080));
        assertEquals(0, b.nearest(24000));
    }

    @Test
    void clampsOutsideTheRange() {
        InstrumentService.Book b = book(100, 200, 300);
        assertEquals(0, b.nearest(1));
        assertEquals(2, b.nearest(10_000));
    }

    @Test
    void tieGoesToTheLowerStrike() {
        assertEquals(0, book(100, 200).nearest(150));
    }
}
