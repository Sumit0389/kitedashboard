package com.kitedash.position;

import java.util.List;
import java.util.Set;

/**
 * A set of positions the loss guard can watch and close: the real Kite account, or the mock account used in dry run.
 * A position is identified by its key, "TRADINGSYMBOL|PRODUCT", because Kite nets positions per symbol and product.
 */
public interface PositionBook {
    /** Total P&L and open count of every position. Called on every tick batch, so it must not touch the network. */
    PositionService.Totals totals();

    /** The same, but only for the positions whose key is in the set. */
    PositionService.Totals totals(Set<String> keys);

    /** Every position priced with the newest ticks. */
    PositionService.Live live();

    /** Open positions as of right now. The exit executor uses this and must never act on stale data. */
    List<PositionService.Pos> fetchOpenFresh();

    static String key(String symbol, String product) {
        return symbol + "|" + product;
    }
}
