package com.kitedash.premium;

import com.kitedash.auth.KiteSession;
import com.kitedash.broker.Leg;
import com.kitedash.broker.OrderSpec;
import com.kitedash.broker.QuoteService;
import com.kitedash.common.MarketClock;
import com.kitedash.config.AppConfig;
import com.kitedash.config.AppProperties;
import com.kitedash.market.Index;
import com.kitedash.market.InstrumentService;
import com.kitedash.ticker.TickerService;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** A simulated trading day: the engine is stepped by hand with a fake clock, fake prices and a fake broker. */
class PremiumDropServiceTest {
    private static final LocalDate DAY = LocalDate.of(2026, 12, 2); // a Wednesday
    private static final LocalDate EXPIRY = LocalDate.of(2026, 12, 8);
    private static final long SPOT_TOKEN = 256265;

    /** Records every order; fills paper orders at the price given. */
    static final class FakeBroker implements PremiumDropBroker {
        String mode = DRY_RUN;
        final List<String> orders = new ArrayList<>();
        Fill sellFill = new Fill(Fill.PENDING, 0, 0, "");
        Fill stop = new Fill(Fill.PENDING, 0, 0, "");
        int shortQty = -1;
        double fillPrice = 0;
        final List<String> cancels = new ArrayList<>();

        @Override public String mode() { return mode; }

        @Override public Leg send(OrderSpec s, String m) {
            orders.add(s.side() + " " + s.qty() + " " + s.symbol() + " " + s.product() + " " + m);
            String status = LIVE.equals(m) ? "PLACED" : "DRY_RUN";
            return new Leg(s.symbol(), s.side(), s.qty(), status, "O" + orders.size(), LIVE.equals(m) ? 0 : fillPrice, "");
        }

        @Override public Fill fill(String ids) { return sellFill; }

        @Override public String placeStop(OrderSpec buy, double trigger, double limit) {
            orders.add("SL " + buy.side() + " " + buy.qty() + " " + buy.symbol() + " " + trigger + "/" + limit);
            return "SL1";
        }

        @Override public Fill stopState(String id) { return stop; }

        @Override public void cancelStop(String id) { cancels.add(id); }

        @Override public int shortQty(String symbol, String product, String m) { return shortQty; }
    }

    final Map<Long, Double> prices = new HashMap<>();
    ZonedDateTime now = DAY.atTime(9, 0).atZone(AppConfig.IST);
    final FakeBroker broker = new FakeBroker();
    final Path dir;
    final InstrumentService instruments = mock(InstrumentService.class);
    final TickerService ticker = mock(TickerService.class);
    final QuoteService quotes = mock(QuoteService.class);
    final KiteSession session = mock(KiteSession.class);
    final MarketClock clock = mock(MarketClock.class);
    final AppProperties props = mock(AppProperties.class);

    PremiumDropServiceTest() throws Exception {
        dir = Files.createTempDirectory("pd-test");
        when(props.dataDir()).thenReturn(dir.toString());
        when(props.market()).thenReturn(new AppProperties.Market("09:15", "15:30", SPOT_TOKEN, 265, 260105, 5));
        when(props.risk()).thenReturn(new AppProperties.Risk(false, true, -1, true, 2, 4000, 3000, 120, "T"));
        when(clock.now()).thenAnswer(i -> now);
        when(clock.today()).thenAnswer(i -> now.toLocalDate());
        when(session.isActive()).thenReturn(true);
        when(ticker.ltp(SPOT_TOKEN)).thenReturn(24000.0);
        when(ticker.freshLtp(anyLong(), anyLong())).thenAnswer(i -> prices.getOrDefault((Long) i.getArgument(0), Double.NaN));

        // five strikes around 24000; the 24100 call and the 23900 put are priced nearest 210
        double[] strikes = {23800, 23900, 24000, 24100, 24200};
        double[] callLtp = {330, 280, 240, 211, 180};
        double[] putLtp = {170, 208, 245, 290, 340};
        InstrumentService.Book book = mock(InstrumentService.Book.class);
        when(book.size()).thenReturn(strikes.length);
        when(book.nearest(anyDouble())).thenReturn(2);
        Map<String, QuoteService.Q> q = new HashMap<>();
        for (int i = 0; i < strikes.length; i++) {
            long k = (long) strikes[i];
            var strike = new InstrumentService.Strike(strikes[i],
                    new InstrumentService.Leg(k * 10 + 1, "NIFTY" + k + "CE", 75), new InstrumentService.Leg(k * 10 + 2, "NIFTY" + k + "PE", 75));
            when(book.at(i)).thenReturn(strike);
            q.put("NFO:NIFTY" + k + "CE", new QuoteService.Q(callLtp[i], Double.NaN, Double.NaN));
            q.put("NFO:NIFTY" + k + "PE", new QuoteService.Q(putLtp[i], Double.NaN, Double.NaN));
        }
        when(instruments.ready()).thenReturn(true);
        when(instruments.expiries(Index.NIFTY)).thenReturn(List.of(EXPIRY));
        when(instruments.book(Index.NIFTY, EXPIRY)).thenReturn(Optional.of(book));
        when(quotes.quotes(any())).thenReturn(q);
    }

    static final long CE = 24100L * 10 + 1, PE = 23900L * 10 + 2;

    PremiumDropService service() {
        return new PremiumDropService(instruments, ticker, quotes, session, clock, props, broker);
    }

    void at(int h, int m) {
        now = DAY.atTime(LocalTime.of(h, m)).atZone(AppConfig.IST);
    }

    PremiumDropService scheduledAndMarked() {
        PremiumDropService s = service();
        assertTrue(s.view().ask());
        s.answer(new PremiumDropService.TodayRequest(true, "NIFTY", "09:30", 2));
        assertEquals("SCHEDULED", s.view().phase());
        at(9, 29);
        s.step();
        assertEquals("SCHEDULED", s.view().phase(), "nothing before the start time");
        at(9, 30);
        s.step();
        var v = s.view();
        assertEquals("WATCHING", v.phase());
        assertEquals(2, v.sides().size());
        var ce = v.sides().get(0);
        var pe = v.sides().get(1);
        assertEquals("NIFTY24100CE", ce.symbol());
        assertEquals(211.0, ce.marked());
        assertEquals(189.9, ce.level());
        assertEquals("NIFTY23900PE", pe.symbol());
        assertEquals(208.0, pe.marked());
        assertEquals(187.2, pe.level());
        return s;
    }

    @Test
    void paperDaySellsTheFirstSideToDropThenStopsOut() {
        PremiumDropService s = scheduledAndMarked();
        prices.put(CE, 195.0);
        prices.put(PE, 190.0);
        at(10, 0);
        s.step();
        assertEquals("WATCHING", s.view().phase(), "a 7% fall is not enough");
        assertTrue(broker.orders.isEmpty());

        broker.fillPrice = 187.0;
        prices.put(PE, 187.0);
        prices.put(CE, 189.0); // both below their levels: the bigger fall wins (CE -10.4% against PE -10.1%)
        s.step();
        var v = s.view();
        assertEquals("SOLD", v.phase());
        assertEquals(1, broker.orders.size());
        assertTrue(broker.orders.get(0).startsWith("SELL 150 NIFTY24100CE NRML DRY_RUN"), broker.orders.toString());
        assertEquals(211.0, v.trade().trigger());
        assertEquals(221.55, v.trade().limit());
        assertTrue(v.trade().appStop());

        // the other side keeps falling: never a second sell
        prices.put(PE, 150.0);
        s.step();
        assertEquals(1, broker.orders.size());

        prices.put(CE, 205.0);
        s.step();
        assertEquals("SOLD", s.view().phase());
        broker.fillPrice = 211.5;
        prices.put(CE, 211.5);
        s.step();
        v = s.view();
        assertEquals("STOPPED_OUT", v.phase());
        assertEquals(2, broker.orders.size());
        assertTrue(broker.orders.get(1).startsWith("BUY 150 NIFTY24100CE NRML DRY_RUN"));
        assertEquals((187.0 - 211.5) * 150, v.trade().pnl(), 1e-6);

        // finished for the day: nothing more, even at 15:14
        at(15, 14);
        s.step();
        assertEquals(2, broker.orders.size());
        assertThrows(RuntimeException.class, () -> s.answer(new PremiumDropService.TodayRequest(true, "NIFTY", "09:30", 2)));
    }

    @Test
    void squaresOffAt1514() {
        PremiumDropService s = scheduledAndMarked();
        broker.fillPrice = 186.0;
        prices.put(PE, 186.0);
        at(11, 0);
        s.step();
        assertEquals("SOLD", s.view().phase());
        prices.put(PE, 120.0);
        at(15, 13);
        s.step();
        assertEquals("SOLD", s.view().phase());
        at(15, 14);
        broker.fillPrice = 120.0;
        s.step();
        var v = s.view();
        assertEquals("SQUARED_OFF", v.phase());
        assertEquals(List.of("SELL 150 NIFTY23900PE NRML DRY_RUN", "BUY 150 NIFTY23900PE NRML DRY_RUN"), broker.orders);
        assertEquals((186.0 - 120.0) * 150, v.trade().pnl(), 1e-6);
    }

    @Test
    void noTradeWhenNothingFallsBy1430() {
        PremiumDropService s = scheduledAndMarked();
        prices.put(CE, 200.0);
        prices.put(PE, 200.0);
        at(14, 29);
        s.step();
        assertEquals("WATCHING", s.view().phase());
        at(14, 30);
        prices.put(PE, 100.0); // too late
        s.step();
        assertEquals("NO_TRADE", s.view().phase());
        assertTrue(broker.orders.isEmpty());
    }

    @Test
    void liveDayWaitsForTheFillPlacesAStopOrderAndSeesItFill() {
        broker.mode = PremiumDropBroker.LIVE;
        PremiumDropService s = scheduledAndMarked();
        prices.put(PE, 187.0);
        at(9, 45);
        s.step();
        assertEquals("ENTERING", s.view().phase());
        assertEquals(List.of("SELL 150 NIFTY23900PE NRML LIVE"), broker.orders);
        s.step();
        assertEquals("ENTERING", s.view().phase(), "still waiting for the fill");

        broker.sellFill = new PremiumDropBroker.Fill(PremiumDropBroker.Fill.COMPLETE, 150, 186.9, "");
        s.step();
        var v = s.view();
        assertEquals("SOLD", v.phase());
        assertEquals("SL BUY 150 NIFTY23900PE 208.0/218.4", broker.orders.get(1));
        assertEquals("SL1", v.trade().stopOrderId());
        assertFalse(v.trade().appStop());

        broker.stop = new PremiumDropBroker.Fill(PremiumDropBroker.Fill.COMPLETE, 150, 209.0, "");
        at(10, 30);
        s.step();
        v = s.view();
        assertEquals("STOPPED_OUT", v.phase());
        assertEquals(2, broker.orders.size(), "Zerodha's stop-loss order did the buy-back");
        assertEquals((186.9 - 209.0) * 150, v.trade().pnl(), 1e-6);
    }

    @Test
    void liveSquareOffCancelsTheStopFirst() {
        broker.mode = PremiumDropBroker.LIVE;
        PremiumDropService s = scheduledAndMarked();
        prices.put(CE, 180.0);
        broker.sellFill = new PremiumDropBroker.Fill(PremiumDropBroker.Fill.COMPLETE, 150, 180.0, "");
        at(10, 0);
        s.step();
        assertEquals("SOLD", s.view().phase());
        at(15, 14);
        broker.stop = new PremiumDropBroker.Fill(PremiumDropBroker.Fill.FAILED, 0, 0, "cancelled");
        broker.shortQty = 150;
        s.step();
        assertEquals("SQUARED_OFF", s.view().phase());
        assertEquals(List.of("SL1"), broker.cancels);
        assertEquals("BUY 150 NIFTY24100CE NRML LIVE", broker.orders.get(2));
    }

    @Test
    void liveSquareOffSkipsAPositionAlreadyClosed() {
        broker.mode = PremiumDropBroker.LIVE;
        PremiumDropService s = scheduledAndMarked();
        prices.put(CE, 180.0);
        broker.sellFill = new PremiumDropBroker.Fill(PremiumDropBroker.Fill.COMPLETE, 150, 180.0, "");
        at(10, 0);
        s.step();
        at(15, 14);
        broker.stop = new PremiumDropBroker.Fill(PremiumDropBroker.Fill.FAILED, 0, 0, "cancelled");
        broker.shortQty = 0; // a loss limit closed it
        s.step();
        assertEquals("SQUARED_OFF", s.view().phase());
        assertEquals(2, broker.orders.size(), "no buy for a position that is not there");
    }

    @Test
    void sellRefusedEndsTheDay() {
        broker.mode = PremiumDropBroker.LIVE;
        PremiumDropService s = scheduledAndMarked();
        broker.sellFill = new PremiumDropBroker.Fill(PremiumDropBroker.Fill.FAILED, 0, 0, "rejected: margin");
        prices.put(CE, 180.0);
        at(10, 0);
        s.step();
        assertEquals("FAILED", s.view().phase());
        prices.put(PE, 100.0);
        s.step();
        assertEquals(1, broker.orders.size());
    }

    @Test
    void stopBeforeATradeAndSayingNo() throws Exception {
        PremiumDropService s = scheduledAndMarked();
        s.stop();
        assertEquals("EXITED", s.view().phase());
        prices.put(CE, 100.0);
        s.step();
        assertTrue(broker.orders.isEmpty());

        PremiumDropService other = new PremiumDropServiceTest().service();
        other.answer(new PremiumDropService.TodayRequest(false, null, null, null));
        var v = other.view();
        assertFalse(v.ask());
        assertEquals("OFF", v.phase());
    }

    @Test
    void manualStopBuysBack() {
        PremiumDropService s = scheduledAndMarked();
        prices.put(CE, 180.0);
        broker.fillPrice = 180.0;
        at(10, 0);
        s.step();
        assertEquals("SOLD", s.view().phase());
        s.stop();
        assertEquals("EXITED", s.view().phase());
        assertEquals("BUY 150 NIFTY24100CE NRML DRY_RUN", broker.orders.get(1));
    }

    @Test
    void restartContinuesTodaysRun() {
        PremiumDropService s = scheduledAndMarked();
        prices.put(PE, 187.0);
        broker.fillPrice = 187.0;
        at(10, 0);
        s.step();
        assertEquals("SOLD", s.view().phase());

        PremiumDropService again = service(); // same data folder
        var v = again.view();
        assertEquals("SOLD", v.phase());
        assertEquals("NIFTY23900PE", v.trade().symbol());
        assertEquals(208.0, v.trade().trigger());
        prices.put(PE, 208.0);
        again.step();
        assertEquals("STOPPED_OUT", again.view().phase());
        assertEquals(2, broker.orders.size());

        // the next day starts clean and asks again
        now = DAY.plusDays(1).atTime(9, 0).atZone(AppConfig.IST);
        var next = service().view();
        assertEquals("IDLE", next.phase());
        assertTrue(next.ask());
        assertEquals("NIFTY", next.settings().index());
        assertEquals(2, next.settings().lots());
    }

    @Test
    void settingsAreChecked() {
        PremiumDropService s = service();
        assertThrows(RuntimeException.class, () -> s.settings(new PremiumDropService.SettingsRequest("BANKNIFTY", null, null)));
        assertThrows(RuntimeException.class, () -> s.settings(new PremiumDropService.SettingsRequest(null, "15:00", null)));
        assertThrows(RuntimeException.class, () -> s.settings(new PremiumDropService.SettingsRequest(null, null, 51)));
        var v = s.settings(new PremiumDropService.SettingsRequest("SENSEX", "09:45", 3));
        assertEquals("SENSEX", v.settings().index());
        assertEquals("09:45", v.settings().startTime());
        assertEquals(3, v.settings().lots());
        assertEquals(300, v.rangeMin());
        assertEquals(350, v.rangeMax());
    }
}
