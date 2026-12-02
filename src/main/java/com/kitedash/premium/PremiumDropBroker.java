package com.kitedash.premium;

import com.kitedash.broker.Leg;
import com.kitedash.broker.OrderSpec;

/**
 * Where the Premium Drop strategy's orders go. The strategy itself is the same in both apps; only this differs:
 * the main app sends to Zerodha (or only logs in dry run), the Mock Trading app fills in the mock account.
 */
public interface PremiumDropBroker {
    String LIVE = "LIVE";
    String DRY_RUN = "DRY_RUN";
    String MOCK = "MOCK";

    /** What an entry made now would do: LIVE, DRY_RUN or MOCK. */
    String mode();

    /** One MARKET order. Never throws: a failure comes back as a leg that is not ok. */
    Leg send(OrderSpec spec, String mode);

    /** LIVE only: where the orders behind these ids stand. */
    Fill fill(String orderIds);

    /** LIVE only: places a stop-loss (SL) buy order and returns its id. Throws with Kite's message when refused. */
    String placeStop(OrderSpec buy, double trigger, double limit);

    /** LIVE only: where a stop-loss order stands. */
    Fill stopState(String orderId);

    /** LIVE only: cancels a pending stop-loss order. Throws with Kite's message when refused. */
    void cancelStop(String orderId);

    /** Units currently held short in this contract, or -1 when that is not known right now. */
    int shortQty(String symbol, String product, String mode);

    /** status: PENDING (still working), COMPLETE (finished with qty filled), FAILED (rejected or cancelled with nothing filled). */
    record Fill(String status, int qty, double avg, String message) {
        public static final String PENDING = "PENDING";
        public static final String COMPLETE = "COMPLETE";
        public static final String FAILED = "FAILED";

        public boolean pending() { return PENDING.equals(status); }
        public boolean complete() { return COMPLETE.equals(status); }
    }
}
