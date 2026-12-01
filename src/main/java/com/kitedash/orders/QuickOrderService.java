package com.kitedash.orders;

import com.kitedash.broker.Leg;
import com.kitedash.broker.OrderRouter;
import com.kitedash.broker.OrderSpec;
import com.kitedash.common.Errors;
import com.kitedash.config.AppProperties;
import com.kitedash.market.Index;
import com.kitedash.market.InstrumentService;
import com.kitedash.risk.RiskEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.List;

/**
 * One-click BUY or SELL from the option chain: one MARKET order for N lots of one strike's call or put.
 * It goes through the {@link OrderRouter}, so dry run is respected exactly as for exits and deploys.
 */
@Service
public class QuickOrderService {
    private static final Logger log = LoggerFactory.getLogger(QuickOrderService.class);
    public static final int MAX_LOTS = 50;

    /** dryRun is what the page showed when the button was pressed; a mismatch means the mode changed and the order is refused. */
    public record Request(String index, String expiry, Double strike, String kind, String side, Integer lots, Boolean dryRun) {}

    public record Result(boolean dryRun, String summary, Leg leg, long at) {}

    private final InstrumentService instruments;
    private final RiskEngine risk;
    private final OrderRouter router;
    private final AppProperties props;

    public QuickOrderService(InstrumentService instruments, RiskEngine risk, OrderRouter router, AppProperties props) {
        this.instruments = instruments;
        this.risk = risk;
        this.router = router;
        this.props = props;
    }

    public Result place(Request r) {
        boolean dryRun = risk.dryRun();
        if (r.dryRun() == null || r.dryRun() != dryRun) {
            throw new Errors.Conflict("Dry run was switched a moment ago. Check the switch at the top and press the button again.");
        }
        OrderSpec spec = resolve(r, props.strategy().product());
        String source = "Option chain " + spec.side();
        log.warn("Option chain order (dryRun={}): {} {} {} {}", dryRun, spec.side(), spec.qty(), spec.symbol(), spec.product());
        Leg leg = router.sequential(List.of(spec), dryRun, props.strategy().tag(), source).get(0);
        String verb = spec.buy() ? "BUY" : "SELL";
        String summary = dryRun
                ? "Dry run: " + verb + " " + spec.qty() + " " + spec.symbol() + " was only logged, nothing was sent"
                : leg.ok() ? verb + " " + spec.qty() + " " + spec.symbol() + " sent at market" + (leg.orderIds().isBlank() ? "" : " (order " + leg.orderIds() + ")")
                : verb + " " + spec.qty() + " " + spec.symbol() + " failed: " + leg.message();
        return new Result(dryRun, summary, leg, System.currentTimeMillis());
    }

    /** Turns the button press into one order: finds the contract and multiplies lots by its lot size. */
    OrderSpec resolve(Request r, String product) {
        Index index = Index.parse(r.index() == null ? "" : r.index());
        if (!Index.CHAIN.contains(index)) throw new Errors.BadRequest("Pick NIFTY or SENSEX.");
        if (!instruments.ready()) throw new Errors.BadRequest("Instruments are still loading. Try again in a moment.");
        LocalDate expiry;
        try {
            expiry = LocalDate.parse(r.expiry() == null ? "" : r.expiry());
        } catch (RuntimeException e) {
            throw new Errors.BadRequest("Expiry must look like 2026-12-01.");
        }
        if (r.strike() == null) throw new Errors.BadRequest("Strike is missing.");
        boolean call;
        if ("CE".equalsIgnoreCase(r.kind())) call = true;
        else if ("PE".equalsIgnoreCase(r.kind())) call = false;
        else throw new Errors.BadRequest("Pick CE or PE.");
        String side = r.side() == null ? "" : r.side().trim().toUpperCase();
        if (!side.equals("BUY") && !side.equals("SELL")) throw new Errors.BadRequest("Side must be BUY or SELL.");
        int lots = r.lots() == null ? 1 : r.lots();
        if (lots < 1 || lots > MAX_LOTS) throw new Errors.BadRequest("Lots must be between 1 and " + MAX_LOTS + ".");

        InstrumentService.Book book = instruments.book(index, expiry)
                .orElseThrow(() -> new Errors.BadRequest("No " + index + " options expire on " + expiry + "."));
        for (int i = 0; i < book.size(); i++) {
            InstrumentService.Strike s = book.at(i);
            if (Math.abs(s.price() - r.strike()) > 1e-6) continue;
            InstrumentService.Leg leg = call ? s.call() : s.put();
            return new OrderSpec(leg.token(), index.optionsExchange, leg.symbol(), product, side, lots * leg.lotSize());
        }
        throw new Errors.BadRequest("No " + index + " " + r.strike() + " " + (call ? "CE" : "PE") + " for " + expiry + ".");
    }
}
