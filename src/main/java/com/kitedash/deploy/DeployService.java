package com.kitedash.deploy;

import com.kitedash.broker.Leg;
import com.kitedash.broker.OrderRouter;
import com.kitedash.broker.OrderSpec;
import com.kitedash.broker.QuoteService;
import com.kitedash.common.Errors;
import com.kitedash.config.AppProperties;
import com.kitedash.market.Index;
import com.kitedash.market.InstrumentService;
import com.kitedash.risk.RiskEngine;
import com.kitedash.ticker.TickerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.*;

/**
 * The Deploy Strategy tab. Search builds candidate trades from live quotes; deploy sends them at market to Zerodha,
 * or, in dry run, only writes them to the log.
 */
@Service
public class DeployService {
    private static final Logger log = LoggerFactory.getLogger(DeployService.class);
    public static final List<String> RATIOS = List.of("1:2", "1:3", "2:3");

    public record IndexInfo(String index, Double spot, int lotSize, List<String> expiries) {}

    public record Options(List<IndexInfo> indices, List<String> ratios, int defaultLots, String product, boolean dryRun, boolean ready) {}

    public record SearchRequest(String index, String expiry, String side, String type, String ratio,
                                Double minPremium, Double maxPremium, Integer strikes, Integer lots) {}

    public record SearchResult(String index, String expiry, double spot, double atmStrike, int lotSize, int lots,
                               String side, String type, String ratio, int strikesConsidered,
                               List<RatioSpread.Candidate> candidates, long at) {}

    /** dryRun is what the page showed when the button was pressed; a mismatch means the mode changed and the order is refused. */
    public record DeployRequest(String index, String expiry, String side, String ratio, Integer lots,
                                String buySymbol, String sellSymbol, String product, Boolean dryRun) {}

    public record DeployResult(boolean dryRun, String summary, List<Leg> legs, long at) {}

    private final InstrumentService instruments;
    private final TickerService ticker;
    private final QuoteService quotes;
    private final RiskEngine risk;
    private final OrderRouter router;
    private final AppProperties props;

    public DeployService(InstrumentService instruments, TickerService ticker, QuoteService quotes, RiskEngine risk,
                         OrderRouter router, AppProperties props) {
        this.instruments = instruments;
        this.ticker = ticker;
        this.quotes = quotes;
        this.risk = risk;
        this.router = router;
        this.props = props;
    }

    public Options options() {
        List<IndexInfo> list = new ArrayList<>();
        for (Index index : Index.CHAIN) {
            List<LocalDate> expiries = instruments.expiries(index);
            int lot = expiries.isEmpty() ? 0 : instruments.book(index, expiries.get(0))
                    .map(b -> b.size() == 0 ? 0 : b.at(0).call().lotSize()).orElse(0);
            double spot = ticker.ltp(index.spotToken(props.market()));
            list.add(new IndexInfo(index.name(), Double.isNaN(spot) ? null : spot, lot, expiries.stream().map(LocalDate::toString).toList()));
        }
        return new Options(list, RATIOS, props.strategy().defaultLots(), props.strategy().product(), risk.dryRun(), instruments.ready());
    }

    // ---------------------------------------------------------------- search

    public SearchResult search(SearchRequest r) {
        Index index = chainIndex(r.index());
        LocalDate expiry = expiry(index, r.expiry());
        InstrumentService.Book book = instruments.book(index, expiry).orElseThrow(() -> new Errors.BadRequest("No strikes for that expiry."));
        RatioSpread.Side side = side(r.side());
        RatioSpread.Type type = type(r.type());
        int[] ratio = ratio(r.ratio());
        int lots = r.lots() == null ? props.strategy().defaultLots() : r.lots();
        int strikes = r.strikes() == null ? 5 : r.strikes();
        if (strikes < 1 || strikes > 30) throw new Errors.BadRequest("Strikes up or down must be between 1 and 30.");
        if (r.minPremium() == null || r.maxPremium() == null) throw new Errors.BadRequest("Enter the premium range, from and to.");
        RatioSpread.Params params = new RatioSpread.Params(side, type, ratio[0], ratio[1], r.minPremium(), r.maxPremium(), lots);
        try {
            RatioSpread.validate(params);
        } catch (IllegalArgumentException e) {
            throw new Errors.BadRequest(e.getMessage());
        }

        double spot = spot(index);
        int atm = book.nearest(spot);
        int from = Math.max(0, atm - strikes), to = Math.min(book.size() - 1, atm + strikes);

        List<InstrumentService.Leg> legs = new ArrayList<>();
        List<Double> strikePrices = new ArrayList<>();
        for (int i = from; i <= to; i++) {
            InstrumentService.Strike s = book.at(i);
            legs.add(side == RatioSpread.Side.CALL ? s.call() : s.put());
            strikePrices.add(s.price());
        }
        String exchange = index.optionsExchange;
        Map<String, QuoteService.Q> q = quotes.quotes(legs.stream().map(l -> QuoteService.key(exchange, l.symbol())).toList());

        List<RatioSpread.Opt> chain = new ArrayList<>();
        for (int i = 0; i < legs.size(); i++) {
            InstrumentService.Leg l = legs.get(i);
            QuoteService.Q quote = q.get(QuoteService.key(exchange, l.symbol()));
            double ltp = quote != null ? quote.ltp() : ticker.ltp(l.token());
            chain.add(new RatioSpread.Opt(strikePrices.get(i), l.token(), l.symbol(), exchange, l.lotSize(), ltp,
                    quote == null ? Double.NaN : quote.bid(), quote == null ? Double.NaN : quote.ask()));
        }
        int lotSize = legs.isEmpty() ? 0 : legs.get(0).lotSize();
        List<RatioSpread.Candidate> found = RatioSpread.search(chain, spot, params, props.strategy().maxResults());
        return new SearchResult(index.name(), expiry.toString(), spot, book.at(atm).price(), lotSize, lots, side.name(), type.name(),
                ratio[0] + ":" + ratio[1], to - from + 1, found, System.currentTimeMillis());
    }

    // ---------------------------------------------------------------- deploy

    public DeployResult deploy(DeployRequest r) {
        boolean dryRun = risk.dryRun();
        if (r.dryRun() == null || r.dryRun() != dryRun) {
            throw new Errors.Conflict("Dry run was switched since you looked at this trade. Search again and review it before deploying.");
        }
        Index index = chainIndex(r.index());
        LocalDate expiry = expiry(index, r.expiry());
        InstrumentService.Book book = instruments.book(index, expiry).orElseThrow(() -> new Errors.BadRequest("No strikes for that expiry."));
        RatioSpread.Side side = side(r.side());
        int[] ratio = ratio(r.ratio());
        int lots = r.lots() == null ? props.strategy().defaultLots() : r.lots();
        if (lots < 1 || lots > 100) throw new Errors.BadRequest("Lots must be between 1 and 100.");
        String product = r.product() == null || r.product().isBlank() ? props.strategy().product() : r.product().trim().toUpperCase();
        if (!product.equals("NRML") && !product.equals("MIS")) throw new Errors.BadRequest("Product must be NRML or MIS.");

        double[] strikeOf = new double[2];
        InstrumentService.Leg buy = find(book, side, r.buySymbol(), strikeOf, 0);
        InstrumentService.Leg sell = find(book, side, r.sellSymbol(), strikeOf, 1);
        double spot = spot(index);
        if (!RatioSpread.followsRule(side, strikeOf[0], strikeOf[1], spot)) {
            throw new Errors.BadRequest("A ratio spread buys the strike nearer the index and sells the one farther away. These strikes do not.");
        }

        int sets = lots * buy.lotSize();
        String exchange = index.optionsExchange;
        // buy first: the hedge is in place before the short options, which also lowers the margin needed
        List<OrderSpec> specs = List.of(
                new OrderSpec(buy.token(), exchange, buy.symbol(), product, "BUY", ratio[0] * sets),
                new OrderSpec(sell.token(), exchange, sell.symbol(), product, "SELL", ratio[1] * sets));
        String source = "Ratio spread " + ratio[0] + ":" + ratio[1];
        log.warn("Deploying {} on {} {} (dryRun={}): BUY {} {} / SELL {} {}", source, index, expiry, dryRun,
                ratio[0] * sets, buy.symbol(), ratio[1] * sets, sell.symbol());
        List<Leg> legs = router.sequential(specs, dryRun, props.strategy().tag(), source);
        boolean allOk = legs.stream().allMatch(Leg::ok);
        String summary = dryRun
                ? "Dry run: nothing was sent to Zerodha, both legs were only logged"
                : "Live: " + (allOk ? "both legs sent" : "not every leg went through, check the legs below");
        return new DeployResult(dryRun, summary, legs, System.currentTimeMillis());
    }

    // ---------------------------------------------------------------- helpers

    private static InstrumentService.Leg find(InstrumentService.Book book, RatioSpread.Side side, String symbol, double[] strikeOut, int slot) {
        if (symbol == null || symbol.isBlank()) throw new Errors.BadRequest("Pick a trade from the search results.");
        for (int i = 0; i < book.size(); i++) {
            InstrumentService.Strike s = book.at(i);
            InstrumentService.Leg l = side == RatioSpread.Side.CALL ? s.call() : s.put();
            if (l.symbol().equals(symbol)) {
                strikeOut[slot] = s.price();
                return l;
            }
        }
        throw new Errors.BadRequest(symbol + " is not a " + side.name().toLowerCase() + " option of that expiry.");
    }

    private double spot(Index index) {
        double spot = ticker.ltp(index.spotToken(props.market()));
        if (!Double.isNaN(spot)) return spot;
        QuoteService.Q q = quotes.quotes(List.of(index.spotKey())).get(index.spotKey());
        if (q == null || !(q.ltp() > 0)) throw new Errors.BadRequest("No price for " + index + " yet. Try again in a moment.");
        return q.ltp();
    }

    private LocalDate expiry(Index index, String iso) {
        if (!instruments.ready()) throw new Errors.BadRequest("Instruments are still loading. Try again in a moment.");
        List<LocalDate> all = instruments.expiries(index);
        if (all.isEmpty()) throw new Errors.BadRequest("No " + index + " options found.");
        if (iso == null || iso.isBlank()) return all.get(0);
        try {
            LocalDate d = LocalDate.parse(iso);
            if (!all.contains(d)) throw new Errors.BadRequest("No " + index + " options expire on " + d + ".");
            return d;
        } catch (java.time.format.DateTimeParseException e) {
            throw new Errors.BadRequest("Expiry must look like 2026-12-01.");
        }
    }

    private static Index chainIndex(String s) {
        Index index = Index.parse(s == null ? "" : s);
        if (!Index.CHAIN.contains(index)) throw new Errors.BadRequest("Pick NIFTY or SENSEX.");
        return index;
    }

    private static RatioSpread.Side side(String s) {
        if ("CALL".equalsIgnoreCase(s) || "CE".equalsIgnoreCase(s)) return RatioSpread.Side.CALL;
        if ("PUT".equalsIgnoreCase(s) || "PE".equalsIgnoreCase(s)) return RatioSpread.Side.PUT;
        throw new Errors.BadRequest("Pick the call side or the put side.");
    }

    private static RatioSpread.Type type(String s) {
        if ("DEBIT".equalsIgnoreCase(s)) return RatioSpread.Type.DEBIT;
        if ("CREDIT".equalsIgnoreCase(s)) return RatioSpread.Type.CREDIT;
        throw new Errors.BadRequest("Pick debit or credit.");
    }

    private static int[] ratio(String s) {
        String v = s == null ? "1:2" : s.trim();
        if (!RATIOS.contains(v)) throw new Errors.BadRequest("Ratio must be one of " + String.join(", ", RATIOS) + ".");
        return RatioSpread.parseRatio(v);
    }
}
