package com.kitedash.broker;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Sends orders to the mock account in dry run and to Zerodha otherwise. Every order in the app goes through here,
 * so dry run is enforced in exactly one place.
 */
@Service
public class OrderRouter {
    private final MockBroker mock;
    private final KiteOrders kite;
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();

    public OrderRouter(MockBroker mock, KiteOrders kite) {
        this.mock = mock;
        this.kite = kite;
    }

    /** Sends the orders together: in parallel when live (each one still paced), in one batch when mock. */
    public List<Leg> parallel(List<OrderSpec> specs, boolean dryRun, String tag, String source) {
        if (specs.isEmpty()) return List.of();
        if (dryRun) return mock.execute(specs, source);

        List<Future<Leg>> futures = new ArrayList<>();
        for (OrderSpec s : specs) futures.add(pool.submit(() -> kite.place(s, tag)));
        List<Leg> out = new ArrayList<>();
        for (int i = 0; i < futures.size(); i++) {
            OrderSpec s = specs.get(i);
            try {
                out.add(futures.get(i).get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                out.add(new Leg(s.symbol(), s.side(), s.qty(), "FAILED", "", 0, "Interrupted"));
            } catch (ExecutionException e) {
                out.add(new Leg(s.symbol(), s.side(), s.qty(), "FAILED", "", 0, String.valueOf(e.getCause().getMessage())));
            }
        }
        return out;
    }

    /** Sends the orders one after another, stopping at the first live failure so a strategy is never left half-built by surprise. */
    public List<Leg> sequential(List<OrderSpec> specs, boolean dryRun, String tag, String source) {
        if (dryRun) return mock.execute(specs, source);
        List<Leg> out = new ArrayList<>();
        for (OrderSpec s : specs) {
            Leg leg = kite.place(s, tag);
            out.add(leg);
            if (!leg.ok()) {
                for (OrderSpec rest : specs.subList(specs.indexOf(s) + 1, specs.size())) {
                    out.add(new Leg(rest.symbol(), rest.side(), rest.qty(), "SKIPPED", "", 0, "Not sent because the previous order failed"));
                }
                break;
            }
        }
        return out;
    }
}
