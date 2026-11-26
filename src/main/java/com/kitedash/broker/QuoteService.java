package com.kitedash.broker;

import com.kitedash.auth.KiteSession;
import com.zerodhatech.models.Depth;
import com.zerodhatech.models.Quote;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Full quotes (last price plus best bid and ask) for a handful of instruments in one REST call.
 * Kite allows about one quote call per second, so callers batch everything they need into a single request.
 */
@Service
public class QuoteService {
    /** bid and ask are NaN when the book is empty. */
    public record Q(double ltp, double bid, double ask) {
        /** Price a market order would most likely get: the ask for a buy, the bid for a sell, else the last price. */
        public double marketPrice(boolean buy) {
            double p = buy ? ask : bid;
            return Double.isFinite(p) && p > 0 ? p : ltp;
        }
    }

    private final KiteSession session;

    public QuoteService(KiteSession session) {
        this.session = session;
    }

    /** @param keys "EXCHANGE:TRADINGSYMBOL", for example "NFO:NIFTY26DEC26000CE" */
    public Map<String, Q> quotes(Collection<String> keys) {
        if (keys.isEmpty()) return Map.of();
        String[] arr = new LinkedHashSet<>(keys).toArray(new String[0]);
        Map<String, Quote> raw = session.call(k -> k.getQuote(arr));
        Map<String, Q> out = new HashMap<>();
        if (raw == null) return out;
        raw.forEach((key, q) -> {
            if (q == null) return;
            double bid = Double.NaN, ask = Double.NaN;
            if (q.depth != null) {
                bid = best(q.depth.buy);
                ask = best(q.depth.sell);
            }
            out.put(key, new Q(q.lastPrice, bid, ask));
        });
        return out;
    }

    private static double best(List<Depth> side) {
        if (side == null || side.isEmpty()) return Double.NaN;
        double p = side.get(0).getPrice();
        return p > 0 ? p : Double.NaN;
    }

    public static String key(String exchange, String symbol) {
        return exchange + ":" + symbol;
    }
}
