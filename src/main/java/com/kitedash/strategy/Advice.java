package com.kitedash.strategy;

import java.util.ArrayList;
import java.util.List;

/** Turns the numbers into a short plain-language read. These are observations and templates, not trade advice. */
final class Advice {
    private Advice() {}

    record Best(String name, String mode, double regimeSharpe, double regimeAnnReturnPct, int regimeBars, String scope) {}

    static List<String> build(String index, Regime.View v, Best best, StrategyAnalyzer.WalkForward wf, String oiBias) {
        List<String> out = new ArrayList<>();
        String vol = v.vol().toLowerCase();

        String trendText = ("Uptrend".equals(v.trend()) ? "an " : "a ") + v.trend().toLowerCase();
        out.add(String.format("%s is in %s with %s volatility as of %s (trend strength ADX %.0f, RSI %.0f, ATR %.0f points or %.1f%% of price).",
                index, trendText, vol, v.asOf(), v.adx(), v.rsi14(), v.atr(), v.atrPct()));

        switch (v.trend()) {
            case "Uptrend" -> out.add(String.format(
                    "Trend-following has the history on its side in uptrends. Pullbacks toward the 20-day average (%,.0f) or the 50-day (%,.0f) have been the usual places to join, rather than chasing strength. Closing below %,.0f (two ATR under the last close) would weaken the case.",
                    v.sma20(), v.sma50(), v.stopLong()));
            case "Downtrend" -> out.add(String.format(
                    "The trend is down, so rallies toward the 20-day average (%,.0f) or the 50-day (%,.0f) have been where sellers returned. A close above %,.0f (two ATR over the last close) would weaken the bearish case.",
                    v.sma20(), v.sma50(), v.stopShort()));
            default -> out.add(String.format(
                    "There is no strong trend (ADX %.0f). Trend-following tends to whipsaw in ranges, and price has been moving between about %,.0f and %,.0f over the last 20 days. Range edges matter more than crossovers here.",
                    v.adx(), v.low20(), v.high20()));
        }

        switch (v.vol()) {
            case "High" -> out.add("Volatility is high compared with the last two years, so option premiums are likely expensive for buyers and moves are larger. Smaller size and defined-risk structures are the usual response.");
            case "Low" -> out.add("Volatility is low compared with the last two years, so option premiums are relatively cheap for buyers, but ranges can also persist and then break sharply.");
            default -> { }
        }

        if (v.stretched()) {
            out.add(String.format("Price looks stretched (RSI %.0f, %.1f%% from the 20-day average). Entering after a stretch has historically offered poorer risk and reward than waiting for a pullback.",
                    v.rsi14(), (v.close() / v.sma20() - 1) * 100));
        }

        if (best != null) {
            out.add(String.format("Looking only at past days with the same market state (%s), the best of the tested strategies was %s (%s): about %+.0f%% a year with a Sharpe of %.1f across %d bars. Treat that as a hint, not a promise.",
                    best.scope(), best.name(), best.mode().toLowerCase(), best.regimeAnnReturnPct(), best.regimeSharpe(), best.regimeBars()));
        }

        if (wf != null) {
            boolean better = wf.oosCagrPct() != null && wf.bhCagrPct() != null && wf.oosCagrPct() > wf.bhCagrPct();
            out.add(String.format("When settings were chosen on past data and then tested on the following unseen months, the strategy approach returned %s a year against %s for simply holding, with a worst drawdown of %s versus %s. %s",
                    pct(wf.oosCagrPct()), pct(wf.bhCagrPct()), pct(wf.oosMaxDdPct()), pct(wf.bhMaxDdPct()),
                    better ? "It beat holding on that test."
                           : "It did not beat holding on return; its value, if any, is in the smaller drawdown."));
        }

        if (oiBias != null) {
            boolean up = "Uptrend".equals(v.trend()), down = "Downtrend".equals(v.trend());
            String agree = ("BULLISH".equals(oiBias) && up) || ("BEARISH".equals(oiBias) && down)
                    ? "That agrees with the price trend."
                    : ("BULLISH".equals(oiBias) && down) || ("BEARISH".equals(oiBias) && up)
                    ? "That conflicts with the price trend, which is a reason for extra caution."
                    : "That gives no strong confirmation either way.";
            out.add("Option open interest from today's captured snapshots leans " + oiBias.toLowerCase() + ". " + agree);
        }

        out.add("This is a description of past behaviour and today's conditions, not a recommendation. Backtests on an index do not include option decay, implied volatility or slippage, and past results do not predict future ones.");
        return out;
    }

    private static String pct(Double v) {
        return v == null ? "n/a" : String.format("%.1f%%", v);
    }
}
