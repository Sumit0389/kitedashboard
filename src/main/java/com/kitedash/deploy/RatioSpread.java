package com.kitedash.deploy;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Ratio spread search. Pure arithmetic, unit tested without Kite.
 *
 * Rule (always): BUY the strike nearer to the spot, SELL the strike farther away, in the out-of-the-money direction.
 * Call side: sell strike above the buy strike. Put side: sell strike below the buy strike.
 * Ratio buy:sell, for example 1:2 buys 1 and sells 2 for every set.
 *
 * Premium is in index points per set, on last traded prices: net = sellRatio x sell price - buyRatio x buy price.
 * Positive is a credit (money received), negative a debit (money paid).
 */
public final class RatioSpread {
    private RatioSpread() {}

    public enum Side { CALL, PUT }

    public enum Type { DEBIT, CREDIT }

    /** One option of the chosen side. bid and ask may be NaN. */
    public record Opt(double strike, long token, String symbol, String exchange, int lotSize, double ltp, double bid, double ask) {}

    public record Params(Side side, Type type, int buyRatio, int sellRatio, double minPremium, double maxPremium, int lots) {}

    /**
     * One buy/sell pair that fits the premium range.
     * netPoints uses last prices; netAtMarket uses the ask for the buy and the bid for the sell (what a market order would likely pay).
     * Rupee figures are for the whole trade (lots x lot size). Breakevens are index levels at expiry; null when there is none.
     */
    public record Candidate(double buyStrike, String buySymbol, double buyLtp, Double buyAsk, int buyQty,
                            double sellStrike, String sellSymbol, double sellLtp, Double sellBid, int sellQty,
                            double width, double netPoints, Double netAtMarket, double netRupees, double maxProfitRupees,
                            double maxProfitAt, Double lowerBreakeven, Double upperBreakeven, String riskNote) {}

    /**
     * @param chain options of one side and expiry within the strike window, any order
     * @param spot  current index level, used for the near/far rule
     */
    public static List<Candidate> search(List<Opt> chain, double spot, Params p, int limit) {
        validate(p);
        double mid = (p.minPremium() + p.maxPremium()) / 2;
        List<Candidate> out = new ArrayList<>();
        for (Opt buy : chain) {
            if (!(buy.ltp() > 0)) continue;
            for (Opt sell : chain) {
                if (!(sell.ltp() > 0)) continue;
                if (!followsRule(p.side(), buy.strike(), sell.strike(), spot)) continue;
                double net = p.sellRatio() * sell.ltp() - p.buyRatio() * buy.ltp();
                double value = p.type() == Type.CREDIT ? net : -net;
                if (value < p.minPremium() || value > p.maxPremium()) continue;
                Candidate c = candidate(buy, sell, net, p);
                if (c != null) out.add(c);
            }
        }
        out.sort(Comparator.comparingDouble((Candidate c) -> Math.abs((p.type() == Type.CREDIT ? c.netPoints() : -c.netPoints()) - mid))
                .thenComparingDouble(Candidate::width));
        return out.size() > limit ? List.copyOf(out.subList(0, limit)) : out;
    }

    /** Buy nearer the spot, sell farther, and the sell strike on the out-of-the-money side of the buy strike. */
    public static boolean followsRule(Side side, double buyStrike, double sellStrike, double spot) {
        boolean direction = side == Side.CALL ? sellStrike > buyStrike : sellStrike < buyStrike;
        return direction && Math.abs(sellStrike - spot) > Math.abs(buyStrike - spot);
    }

    public static void validate(Params p) {
        if (p.buyRatio() < 1 || p.sellRatio() <= p.buyRatio()) throw new IllegalArgumentException("The sell side of the ratio must be larger than the buy side, for example 1:2.");
        if (p.lots() < 1) throw new IllegalArgumentException("Lots must be at least 1.");
        if (p.minPremium() < 0 || p.maxPremium() < p.minPremium()) throw new IllegalArgumentException("Premium range must be from a lower to a higher number, both zero or more.");
    }

    private static Candidate candidate(Opt buy, Opt sell, double net, Params p) {
        int lotSize = buy.lotSize();
        int sets = p.lots() * lotSize;
        double width = Math.abs(sell.strike() - buy.strike());
        // best case at expiry: index exactly at the sell strike, the bought options are worth the full width
        double maxProfit = width * p.buyRatio() + net;
        if (maxProfit <= 0) return null; // cannot make money anywhere
        int extra = p.sellRatio() - p.buyRatio(); // naked short options per set

        Double lower = null, upper = null;
        String note;
        if (p.side() == Side.CALL) {
            upper = sell.strike() + maxProfit / extra;
            if (net < 0) lower = buy.strike() + (-net) / p.buyRatio();
            note = "Loss grows without limit above " + level(upper) + " (" + extra + " naked call" + (extra > 1 ? "s" : "") + " per set).";
        } else {
            lower = sell.strike() - maxProfit / extra;
            if (net < 0) upper = buy.strike() - (-net) / p.buyRatio();
            note = "Loss grows below " + level(lower) + " until the index reaches zero (" + extra + " naked put" + (extra > 1 ? "s" : "") + " per set).";
        }

        Double buyAsk = finite(buy.ask()), sellBid = finite(sell.bid());
        Double atMarket = buyAsk != null && sellBid != null ? p.sellRatio() * sellBid - p.buyRatio() * buyAsk : null;
        return new Candidate(buy.strike(), buy.symbol(), buy.ltp(), buyAsk, p.buyRatio() * sets,
                sell.strike(), sell.symbol(), sell.ltp(), sellBid, p.sellRatio() * sets,
                width, round(net), atMarket == null ? null : round(atMarket), round(net * sets), round(maxProfit * sets),
                sell.strike(), lower == null ? null : round(lower), upper == null ? null : round(upper), note);
    }

    /** "1:2" -> {1, 2} */
    public static int[] parseRatio(String ratio) {
        try {
            String[] parts = ratio.split(":");
            return new int[]{Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim())};
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Ratio must look like 1:2.");
        }
    }

    private static Double finite(double v) {
        return Double.isFinite(v) && v > 0 ? v : null;
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String level(double v) {
        return String.valueOf(Math.round(v));
    }
}
