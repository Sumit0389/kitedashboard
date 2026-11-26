package com.kitedash.oi;

import com.kitedash.store.OiStore;

import java.util.*;

/**
 * Pure open-interest maths: totals, put/call ratio, support and resistance, max pain, and the usual
 * "who is adding what" classification. No I/O, so it is easy to test.
 */
public final class OiAnalyzer {
    private OiAnalyzer() {}

    /** Call and put data merged for one strike. */
    public record StrikeRow(double strike, long callOi, long putOi, long callChg, long putChg,
                            Double callPremiumChgPct, Double putPremiumChgPct) {}

    public record Totals(long callOi, long putOi, Double pcr, long nearCallOi, long nearPutOi, Double nearPcr,
                         long callChg, long putChg, Double callChgPct, Double putChgPct) {}

    public record Levels(Double resistance, Double support, Double maxPain) {}

    public record Result(Totals totals, Levels levels, List<StrikeRow> strikes, List<String> readout, String bias) {}

    private record Side(long oi, double ltp) {}

    private static final double BIAS_THRESHOLD = 0.02;

    /**
     * @param now            contracts at the latest snapshot
     * @param base           contracts at the comparison snapshot, or null when there is nothing to compare with
     * @param spot           index price at the latest snapshot
     * @param rangePercent   strikes within +/- this percent of spot are analysed
     * @param nearStrikes    how many strikes either side of ATM count as "near the money"
     * @param baseLabel      text such as "market open", used in the readout
     */
    public static Result analyze(List<OiStore.Row> now, List<OiStore.Row> base, double spot, double rangePercent,
                                 int nearStrikes, String baseLabel) {
        double low = spot * (1 - rangePercent / 100.0), high = spot * (1 + rangePercent / 100.0);
        TreeMap<Double, Side[]> cur = merge(now, low, high);
        TreeMap<Double, Side[]> old = base == null ? new TreeMap<>() : merge(base, low, high);

        List<StrikeRow> rows = new ArrayList<>();
        long callOi = 0, putOi = 0, callChg = 0, putChg = 0, oldCall = 0, oldPut = 0;
        for (Map.Entry<Double, Side[]> e : cur.entrySet()) {
            Side c = e.getValue()[0], p = e.getValue()[1];
            Side[] o = old.get(e.getKey());
            long cOld = o == null || o[0] == null ? 0 : o[0].oi();
            long pOld = o == null || o[1] == null ? 0 : o[1].oi();
            long cNow = c == null ? 0 : c.oi(), pNow = p == null ? 0 : p.oi();
            callOi += cNow;
            putOi += pNow;
            oldCall += cOld;
            oldPut += pOld;
            long cd = base == null ? 0 : cNow - cOld, pd = base == null ? 0 : pNow - pOld;
            callChg += cd;
            putChg += pd;
            rows.add(new StrikeRow(e.getKey(), cNow, pNow, cd, pd,
                    base == null ? null : premiumChange(c, o == null ? null : o[0]),
                    base == null ? null : premiumChange(p, o == null ? null : o[1])));
        }

        // near the money: the strikes closest to spot
        List<Double> strikes = new ArrayList<>(cur.keySet());
        int atm = nearestIndex(strikes, spot);
        long nearCall = 0, nearPut = 0;
        for (int i = Math.max(0, atm - nearStrikes); i <= Math.min(strikes.size() - 1, atm + nearStrikes) && !strikes.isEmpty(); i++) {
            Side[] s = cur.get(strikes.get(i));
            nearCall += s[0] == null ? 0 : s[0].oi();
            nearPut += s[1] == null ? 0 : s[1].oi();
        }

        Totals totals = new Totals(callOi, putOi, ratio(putOi, callOi), nearCall, nearPut, ratio(nearPut, nearCall),
                callChg, putChg, base == null ? null : pct(callChg, oldCall), base == null ? null : pct(putChg, oldPut));
        Levels levels = levels(rows);
        String bias = base == null ? "NEUTRAL" : bias(rows, callOi + putOi);
        return new Result(totals, levels, rows, readout(totals, levels, rows, spot, baseLabel, base != null, bias), bias);
    }

    // ---------------------------------------------------------------- building blocks

    private static TreeMap<Double, Side[]> merge(List<OiStore.Row> rows, double low, double high) {
        TreeMap<Double, Side[]> m = new TreeMap<>();
        for (OiStore.Row r : rows) {
            if (r.strike() < low || r.strike() > high) continue;
            Side[] pair = m.computeIfAbsent(r.strike(), k -> new Side[2]);
            pair[r.call() ? 0 : 1] = new Side(r.oi(), r.ltp());
        }
        return m;
    }

    private static Double premiumChange(Side now, Side before) {
        if (now == null || before == null || before.ltp() <= 0) return null;
        return (now.ltp() - before.ltp()) / before.ltp() * 100.0;
    }

    static int nearestIndex(List<Double> sorted, double spot) {
        int best = 0;
        for (int i = 1; i < sorted.size(); i++) {
            if (Math.abs(sorted.get(i) - spot) < Math.abs(sorted.get(best) - spot)) best = i;
        }
        return best;
    }

    private static Double ratio(long a, long b) {
        return b == 0 ? null : (double) a / b;
    }

    private static Double pct(long change, long before) {
        return before <= 0 ? null : change * 100.0 / before;
    }

    /** Resistance = strike with most call OI, support = most put OI, max pain = strike where option buyers lose most. */
    static Levels levels(List<StrikeRow> rows) {
        if (rows.isEmpty()) return new Levels(null, null, null);
        StrikeRow maxCall = rows.get(0), maxPut = rows.get(0);
        for (StrikeRow r : rows) {
            if (r.callOi() > maxCall.callOi()) maxCall = r;
            if (r.putOi() > maxPut.putOi()) maxPut = r;
        }
        double bestPain = Double.MAX_VALUE;
        Double pain = null;
        for (StrikeRow candidate : rows) {
            double k = candidate.strike(), total = 0;
            for (StrikeRow r : rows) {
                total += r.callOi() * Math.max(0, k - r.strike()) + r.putOi() * Math.max(0, r.strike() - k);
            }
            if (total < bestPain) {
                bestPain = total;
                pain = k;
            }
        }
        return new Levels(maxCall.callOi() > 0 ? maxCall.strike() : null, maxPut.putOi() > 0 ? maxPut.strike() : null, pain);
    }

    /** What an OI change plus a premium change usually means. Premium moves also reflect the index, so this is a heuristic. */
    static String classify(boolean call, long oiChange, Double premiumChangePct) {
        if (premiumChangePct == null) return oiChange > 0 ? "OI added" : "OI removed";
        boolean up = premiumChangePct > 0;
        if (oiChange > 0) return up ? (call ? "call buying" : "put buying") : (call ? "call writing" : "put writing");
        return up ? "short covering" : "long unwinding";
    }

    /** Net bullish (+) or bearish (-) weight of everything that changed, as a share of total OI. */
    static String bias(List<StrikeRow> rows, long totalOi) {
        if (totalOi <= 0) return "NEUTRAL";
        double score = 0;
        for (StrikeRow r : rows) {
            score += weight(true, r.callChg(), r.callPremiumChgPct());
            score += weight(false, r.putChg(), r.putPremiumChgPct());
        }
        double share = score / totalOi;
        return share > BIAS_THRESHOLD ? "BULLISH" : share < -BIAS_THRESHOLD ? "BEARISH" : "NEUTRAL";
    }

    private static double weight(boolean call, long oiChange, Double premium) {
        if (oiChange == 0 || premium == null) return 0;
        boolean up = premium > 0;
        double size = Math.abs(oiChange);
        if (oiChange > 0) {
            if (call) return up ? size : -size;      // call buying bullish, call writing bearish (caps the upside)
            return up ? -size : size;                // put buying bearish, put writing bullish (supports the downside)
        }
        if (call) return up ? size : -size;          // call short covering bullish, call long unwinding bearish
        return up ? -size : size;                    // put short covering bearish, put long unwinding bullish
    }

    // ---------------------------------------------------------------- plain-language readout

    private static List<String> readout(Totals t, Levels lv, List<StrikeRow> rows, double spot, String baseLabel,
                                        boolean hasBase, String bias) {
        List<String> out = new ArrayList<>();
        if (rows.isEmpty()) {
            out.add("No open interest was captured near the current price for this expiry.");
            return out;
        }
        out.add(String.format("Total call OI is %s and put OI is %s, a put/call ratio of %s. Near the money it is %s.",
                lakh(t.callOi()), lakh(t.putOi()), fmt2(t.pcr()), fmt2(t.nearPcr())));

        if (lv.resistance() != null && lv.support() != null) {
            out.add(String.format("The heaviest call OI is at %s (a likely ceiling) and the heaviest put OI is at %s (a likely floor). Spot is %s. Max pain is %s.",
                    strike(lv.resistance()), strike(lv.support()), strike(spot), lv.maxPain() == null ? "unclear" : strike(lv.maxPain())));
        }

        if (hasBase) {
            String faster = Math.abs(t.putChg() - t.callChg()) < 0.02 * Math.max(1, t.callOi() + t.putOi())
                    ? "Both sides are adding at a similar pace."
                    : t.putChg() > t.callChg() ? "The put side is growing faster." : "The call side is growing faster.";
            out.add(String.format("Since %s call OI changed by %s%s and put OI by %s%s. %s",
                    baseLabel, signedLakh(t.callChg()), pctText(t.callChgPct()), signedLakh(t.putChg()), pctText(t.putChgPct()), faster));

            addMoves(out, rows, true);
            addMoves(out, rows, false);

            out.add(switch (bias) {
                case "BULLISH" -> "Overall, the changes lean bullish: put writers and call buyers are more active than call writers.";
                case "BEARISH" -> "Overall, the changes lean bearish: call writers and put buyers are more active than put writers.";
                default -> "Overall, the changes are balanced, with no clear lean from open interest.";
            });
        } else {
            out.add("There is no earlier snapshot to compare with yet, so only the current picture is shown.");
        }
        return out;
    }

    private static void addMoves(List<String> out, List<StrikeRow> rows, boolean call) {
        List<StrikeRow> sorted = new ArrayList<>(rows);
        sorted.sort(Comparator.comparingLong((StrikeRow r) -> Math.abs(call ? r.callChg() : r.putChg())).reversed());
        long total = 0;
        for (StrikeRow r : rows) total += call ? r.callOi() : r.putOi();
        List<String> parts = new ArrayList<>();
        for (StrikeRow r : sorted) {
            if (parts.size() == 2) break;
            long chg = call ? r.callChg() : r.putChg();
            if (Math.abs(chg) < Math.max(1, total * 0.02)) continue; // ignore small moves
            Double prem = call ? r.callPremiumChgPct() : r.putPremiumChgPct();
            parts.add(String.format("%s at %s (%s%s)", classify(call, chg, prem), strike(r.strike()), signedLakh(chg),
                    prem == null ? "" : String.format(", premium %+.0f%%", prem)));
        }
        if (!parts.isEmpty()) out.add((call ? "Biggest call moves: " : "Biggest put moves: ") + String.join("; ", parts) + ".");
    }

    // ---------------------------------------------------------------- formatting

    static String lakh(long v) {
        return Math.abs(v) >= 100_000 ? String.format("%.2fL", v / 100_000.0) : String.format("%,d", v);
    }

    static String signedLakh(long v) {
        return (v >= 0 ? "+" : "-") + lakh(Math.abs(v));
    }

    private static String pctText(Double p) {
        return p == null ? "" : String.format(" (%+.1f%%)", p);
    }

    private static String fmt2(Double v) {
        return v == null ? "n/a" : String.format("%.2f", v);
    }

    private static String strike(double v) {
        return String.format("%,.0f", v);
    }
}
