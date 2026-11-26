package com.kitedash.market;

import com.kitedash.common.Errors;
import com.kitedash.common.Events;
import com.kitedash.common.Num;
import com.kitedash.config.AppProperties;
import com.kitedash.ticker.TickerService;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps a window of strikes (ATM +/- N) per index, subscribes exactly those tokens in full mode,
 * and renders them from the tick cache. The window re-centres by itself when the spot moves to a new strike.
 */
@Service
public class OptionChainService {
    public record Side(Double ltp, Double changePct, Double oi) {}

    public record Row(double strike, boolean atm, Side call, Side put) {}

    public record ChainView(String index, boolean ready, Double spot, String expiry, List<String> expiries, List<Row> rows) {}

    private record Window(LocalDate expiry, int from, int to) {}

    private final InstrumentService instruments;
    private final TickerService ticker;
    private final AppProperties props;

    private final Map<Index, LocalDate> selected = new ConcurrentHashMap<>();
    private final Map<Index, Window> windows = new ConcurrentHashMap<>();

    public OptionChainService(InstrumentService instruments, TickerService ticker, AppProperties props) {
        this.instruments = instruments;
        this.ticker = ticker;
        this.props = props;
    }

    @EventListener
    public void onSessionEnded(Events.SessionEnded e) {
        windows.clear();
        selected.clear();
    }

    public long spotToken(Index index) {
        return index.spotToken(props.market());
    }

    public void selectExpiry(Index index, String iso) {
        LocalDate d;
        try {
            d = LocalDate.parse(iso);
        } catch (RuntimeException e) {
            throw new Errors.BadRequest("Expiry must look like 2026-11-26.");
        }
        if (!instruments.expiries(index).contains(d)) throw new Errors.BadRequest("No " + index + " options expire on " + d + ".");
        selected.put(index, d);
        refresh();
    }

    /** Recomputes every window and re-subscribes only when one of them moved. Called by the push loop. */
    public synchronized void refresh() {
        if (!instruments.ready()) return;
        boolean changed = false;
        int n = props.market().strikesEachSide();

        for (Index index : Index.CHAIN) {
            LocalDate expiry = effectiveExpiry(index);
            double spot = ticker.ltp(spotToken(index));
            if (expiry == null || Double.isNaN(spot)) continue;
            Optional<InstrumentService.Book> book = instruments.book(index, expiry);
            if (book.isEmpty()) continue;

            int atm = book.get().nearest(spot);
            Window w = new Window(expiry, Math.max(0, atm - n), Math.min(book.get().size() - 1, atm + n));
            if (!w.equals(windows.put(index, w))) changed = true;
        }
        if (changed) publishSubscription();
    }

    private void publishSubscription() {
        Set<Long> tokens = new HashSet<>();
        windows.forEach((index, w) -> instruments.book(index, w.expiry()).ifPresent(book -> {
            for (int i = w.from(); i <= w.to(); i++) {
                tokens.add(book.at(i).call().token());
                tokens.add(book.at(i).put().token());
            }
        }));
        ticker.setSubscription("chain", tokens, true); // full mode: the only mode that carries open interest
    }

    public ChainView view(Index index) {
        List<LocalDate> expiries = instruments.expiries(index);
        List<String> expiryText = expiries.stream().map(LocalDate::toString).toList();
        double spot = ticker.ltp(spotToken(index));
        Window w = windows.get(index);
        if (w == null) return new ChainView(index.name(), instruments.ready(), Num.json(spot), null, expiryText, List.of());

        Optional<InstrumentService.Book> book = instruments.book(index, w.expiry());
        if (book.isEmpty()) return new ChainView(index.name(), instruments.ready(), Num.json(spot), w.expiry().toString(), expiryText, List.of());

        int atm = book.get().nearest(spot);
        List<Row> rows = new ArrayList<>(w.to() - w.from() + 1);
        for (int i = w.from(); i <= w.to(); i++) {
            InstrumentService.Strike s = book.get().at(i);
            rows.add(new Row(s.price(), i == atm, side(s.call()), side(s.put())));
        }
        return new ChainView(index.name(), true, Num.json(spot), w.expiry().toString(), expiryText, rows);
    }

    private Side side(InstrumentService.Leg leg) {
        return ticker.quote(leg.token())
                .map(q -> new Side(Num.json(q.ltp()), Num.json(q.changePct()), Num.json(q.oi())))
                .orElse(new Side(null, null, null));
    }

    private LocalDate effectiveExpiry(Index index) {
        List<LocalDate> all = instruments.expiries(index);
        if (all.isEmpty()) return null;
        LocalDate pick = selected.get(index);
        return pick != null && all.contains(pick) ? pick : all.get(0);
    }
}
