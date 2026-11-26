package com.kitedash.broker;

import com.kitedash.position.PnlMath;
import com.kitedash.position.PositionService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MockLedgerTest {
    private static long id = 1;

    private static MockLedger.Order o(String symbol, String product, String side, int qty, double price, String status) {
        return new MockLedger.Order(id++, 0, 1, "NFO", symbol, product, side, qty, price, status, "test", "");
    }

    @Test
    void reduceThenFlipThroughZero() {
        List<PositionService.Pos> ps = MockLedger.positions(List.of(
                o("X", "NRML", "BUY", 100, 10, "FILLED"),
                o("X", "NRML", "SELL", 40, 12, "FILLED"),     // books 40 x 2 = 80
                o("X", "NRML", "SELL", 100, 11, "FILLED")));  // books 60 x 1 = 60, then 40 short at 11
        assertEquals(1, ps.size());
        PositionService.Pos p = ps.get(0);
        assertEquals(-40, p.qty());
        assertEquals(11, p.avg(), 1e-9);
        assertEquals(140, p.realised(), 1e-9);
        // the broker formula agrees with average-cost accounting
        assertEquals(140, PnlMath.pnl(p.sellValue(), p.buyValue(), p.qty(), 11, 1), 1e-9);
        assertEquals(100, PnlMath.pnl(p.sellValue(), p.buyValue(), p.qty(), 12, 1), 1e-9); // short loses 40 when price rises 1
    }

    @Test
    void closedPositionKeepsBookedProfit() {
        PositionService.Pos p = MockLedger.positions(List.of(
                o("Y", "NRML", "SELL", 150, 70, "FILLED"),
                o("Y", "NRML", "BUY", 150, 50, "FILLED"))).get(0);
        assertEquals(0, p.qty());
        assertEquals(3000, p.realised(), 1e-9);
        assertEquals(3000, PnlMath.pnl(p.sellValue(), p.buyValue(), 0, 0, 1), 1e-9);
    }

    @Test
    void rejectedOrdersAndProductsAreKeptApart() {
        List<PositionService.Pos> ps = MockLedger.positions(List.of(
                o("Z", "NRML", "BUY", 75, 20, "FILLED"),
                o("Z", "MIS", "BUY", 75, 21, "FILLED"),
                o("Z", "NRML", "BUY", 75, 0, "REJECTED")));
        assertEquals(2, ps.size());
        assertEquals(75, ps.get(0).qty());
        assertEquals("Z|NRML", ps.get(0).key());
        assertEquals("Z|MIS", ps.get(1).key());
    }

    @Test
    void addingAveragesTheCost() {
        PositionService.Pos p = MockLedger.positions(List.of(
                o("W", "NRML", "BUY", 50, 10, "FILLED"),
                o("W", "NRML", "BUY", 150, 14, "FILLED"))).get(0);
        assertEquals(200, p.qty());
        assertEquals(13, p.avg(), 1e-9);
    }
}
