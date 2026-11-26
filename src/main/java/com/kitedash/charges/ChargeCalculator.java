package com.kitedash.charges;

import com.kitedash.config.AppProperties;

import java.util.List;

/**
 * Zerodha's F&O charges, as in their brokerage calculator.
 *
 * Brokerage is per executed order (futures: the lower of a flat amount and a percentage; options: flat).
 * STT and stamp duty fall on one side only (sell and buy). Exchange charges, SEBI charges and the sides
 * are linear in turnover, and GST is charged on brokerage + exchange charges + SEBI charges.
 */
public final class ChargeCalculator {
    private ChargeCalculator() {}

    public enum Kind { FUTURES, OPTIONS }

    /** One executed order. value is quantity times average price (premium turnover for options). */
    public record Fill(boolean bse, Kind kind, boolean buy, double value) {}

    public record Breakdown(int orders, double buyValue, double sellValue, double turnover, double brokerage, double stt,
                            double exchange, double gst, double sebi, double stamp, double total) {
        public static final Breakdown EMPTY = new Breakdown(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);

        public Breakdown plus(Breakdown o) {
            return new Breakdown(orders + o.orders, buyValue + o.buyValue, sellValue + o.sellValue, turnover + o.turnover,
                    brokerage + o.brokerage, stt + o.stt, exchange + o.exchange, gst + o.gst, sebi + o.sebi, stamp + o.stamp, total + o.total);
        }
    }

    public record Section(Breakdown futures, Breakdown options, Breakdown total) {
        public static final Section EMPTY = new Section(Breakdown.EMPTY, Breakdown.EMPTY, Breakdown.EMPTY);
    }

    public static Section section(List<Fill> fills, AppProperties.Charges rates, boolean rounded) {
        Breakdown f = compute(fills, Kind.FUTURES, rates, rounded), o = compute(fills, Kind.OPTIONS, rates, rounded);
        return new Section(f, o, f.plus(o));
    }

    /**
     * @param rounded true to round like the Zerodha calculator (STT and stamp duty to a whole rupee, the rest to paise).
     *                false keeps full precision, which is what per-order estimates use so they add up.
     */
    public static Breakdown compute(List<Fill> fills, Kind kind, AppProperties.Charges r, boolean rounded) {
        int orders = 0;
        double buy = 0, sell = 0, brokerage = 0, exchange = 0;
        for (Fill f : fills) {
            if (f.kind() != kind) continue;
            orders++;
            if (f.buy()) buy += f.value(); else sell += f.value();
            brokerage += kind == Kind.FUTURES ? Math.min(r.brokeragePerOrder(), f.value() * r.futuresBrokeragePct() / 100) : r.brokeragePerOrder();
            AppProperties.Venue v = f.bse() ? r.bse() : r.nse();
            exchange += f.value() * (kind == Kind.FUTURES ? v.futuresPct() : v.optionsPct()) / 100;
        }
        double turnover = buy + sell;
        double sebi = turnover * r.sebiPerCrore() / 10_000_000.0;
        double stt = sell * (kind == Kind.FUTURES ? r.sttFuturesSellPct() : r.sttOptionsSellPct()) / 100;
        double stamp = buy * (kind == Kind.FUTURES ? r.stampFuturesBuyPct() : r.stampOptionsBuyPct()) / 100;

        if (rounded) {
            brokerage = paise(brokerage);
            exchange = paise(exchange);
            sebi = paise(sebi);
            stt = r.roundToRupee() ? rupee(stt) : paise(stt);
            stamp = r.roundToRupee() ? rupee(stamp) : paise(stamp);
        }
        double gst = (brokerage + exchange + sebi) * r.gstPct() / 100;
        if (rounded) gst = paise(gst);
        double total = brokerage + stt + exchange + gst + sebi + stamp;
        if (rounded) total = paise(total);
        return new Breakdown(orders, buy, sell, turnover, brokerage, stt, exchange, gst, sebi, stamp, total);
    }

    /** Full-precision total charges of one order. */
    public static double single(Fill fill, AppProperties.Charges rates) {
        return compute(List.of(fill), fill.kind(), rates, false).total();
    }

    static double paise(double x) {
        return Math.round(x * 100.0) / 100.0;
    }

    static double rupee(double x) {
        return Math.floor(x + 0.5);
    }
}
