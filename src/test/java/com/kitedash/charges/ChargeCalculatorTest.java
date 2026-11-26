package com.kitedash.charges;

import com.kitedash.charges.ChargeCalculator.Breakdown;
import com.kitedash.charges.ChargeCalculator.Fill;
import com.kitedash.charges.ChargeCalculator.Kind;
import com.kitedash.config.AppProperties;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** The numbers below are copied from Zerodha's brokerage calculator (the NSE and BSE screenshots). */
class ChargeCalculatorTest {
    private static final AppProperties.Charges RATES = new AppProperties.Charges(true, 10_000, 20, 0.03, 18, 10, 0.05, 0.15,
            0.002, 0.003, true, new AppProperties.Venue(0.00183, 0.03553), new AppProperties.Venue(0, 0.0325));

    private static Breakdown run(Kind kind, boolean bse, double value) {
        // buy 1 order, sell 1 order, each of the given value
        return ChargeCalculator.compute(List.of(new Fill(bse, kind, true, value), new Fill(bse, kind, false, value)), kind, RATES, true);
    }

    private static void check(Breakdown b, double turnover, double brokerage, double stt, double exchange, double gst, double sebi, double stamp, double total) {
        assertEquals(turnover, b.turnover(), 1e-6);
        assertEquals(brokerage, b.brokerage(), 1e-9);
        assertEquals(stt, b.stt(), 1e-9);
        assertEquals(exchange, b.exchange(), 1e-9);
        assertEquals(gst, b.gst(), 1e-9);
        assertEquals(sebi, b.sebi(), 1e-9);
        assertEquals(stamp, b.stamp(), 1e-9);
        assertEquals(total, b.total(), 1e-9);
    }

    @Test
    void nseFuturesMatchesZerodha() {
        check(run(Kind.FUTURES, false, 1_000_000), 2_000_000, 40, 500, 36.6, 14.15, 2, 20, 612.75);
    }

    @Test
    void nseOptionsMatchesZerodha() {
        check(run(Kind.OPTIONS, false, 10_000), 20_000, 40, 15, 7.11, 8.48, 0.02, 0, 70.61);
    }

    @Test
    void bseFuturesMatchesZerodha() {
        check(run(Kind.FUTURES, true, 1_000_000), 2_000_000, 40, 500, 0, 7.56, 2, 20, 569.56);
    }

    @Test
    void bseOptionsMatchesZerodha() {
        check(run(Kind.OPTIONS, true, 10_000), 20_000, 40, 15, 6.5, 8.37, 0.02, 0, 69.89);
    }

    @Test
    void futuresBrokerageIsCappedByThePercentageOnSmallOrders() {
        Breakdown b = ChargeCalculator.compute(List.of(new Fill(false, Kind.FUTURES, true, 10_000)), Kind.FUTURES, RATES, false);
        assertEquals(3.0, b.brokerage(), 1e-9);   // 0.03% of 10,000 is below the flat 20
    }

    @Test
    void buyingToCloseAShortPaysNoSttButPaysStampDuty() {
        Breakdown b = ChargeCalculator.compute(List.of(new Fill(false, Kind.OPTIONS, true, 10_000)), Kind.OPTIONS, RATES, false);
        assertEquals(0.0, b.stt(), 1e-12);
        assertEquals(0.30, b.stamp(), 1e-9);
    }

    @Test
    void sellingToCloseALongPaysSttButNoStampDuty() {
        Breakdown b = ChargeCalculator.compute(List.of(new Fill(false, Kind.OPTIONS, false, 10_000)), Kind.OPTIONS, RATES, false);
        assertEquals(15.0, b.stt(), 1e-9);
        assertEquals(0.0, b.stamp(), 1e-12);
    }

    @Test
    void brokerageIsPerExecutedOrder() {
        List<Fill> three = List.of(new Fill(false, Kind.OPTIONS, true, 5_000), new Fill(false, Kind.OPTIONS, true, 5_000), new Fill(false, Kind.OPTIONS, false, 10_000));
        assertEquals(60.0, ChargeCalculator.compute(three, Kind.OPTIONS, RATES, true).brokerage(), 1e-9);
    }

    @Test
    void sectionTotalIsFuturesPlusOptions() {
        List<Fill> mixed = List.of(new Fill(false, Kind.FUTURES, true, 1_000_000), new Fill(false, Kind.FUTURES, false, 1_000_000),
                new Fill(false, Kind.OPTIONS, true, 10_000), new Fill(false, Kind.OPTIONS, false, 10_000));
        ChargeCalculator.Section s = ChargeCalculator.section(mixed, RATES, true);
        assertEquals(612.75 + 70.61, s.total().total(), 1e-9);
        assertEquals(4, s.total().orders());
    }

    @Test
    void perOrderEstimatesAddUpToTheUnroundedAggregate() {
        List<Fill> fills = List.of(new Fill(false, Kind.OPTIONS, true, 7_300), new Fill(false, Kind.OPTIONS, false, 9_100), new Fill(true, Kind.OPTIONS, false, 4_200));
        double sum = 0;
        for (Fill f : fills) sum += ChargeCalculator.single(f, RATES);
        assertEquals(ChargeCalculator.compute(fills, Kind.OPTIONS, RATES, false).total(), sum, 1e-9);
    }

    @Test
    void onlyIndexAndStockFnoSymbolsAreRecognised() {
        assertEquals(Kind.OPTIONS, ChargeService.kind("NFO", "NIFTY2612324300CE"));
        assertEquals(Kind.OPTIONS, ChargeService.kind("BFO", "SENSEX2612679800PE"));
        assertEquals(Kind.FUTURES, ChargeService.kind("NFO", "NIFTY26NOVFUT"));
        assertNull(ChargeService.kind("NSE", "RELIANCE"));
        assertNull(ChargeService.kind("MCX", "GOLDM26NOVFUT"));
    }
}
