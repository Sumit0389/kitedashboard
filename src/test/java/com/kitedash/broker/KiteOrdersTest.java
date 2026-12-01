package com.kitedash.broker;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KiteOrdersTest {
    @Test
    void freezeLimitRefusalsFallBackToAutoSlice() {
        assertTrue(KiteOrders.aboveFreezeLimit("Quantity exceeds the freeze quantity of 1755"));
        assertTrue(KiteOrders.aboveFreezeLimit("Order quantity is above FREEZE limit"));
        assertTrue(KiteOrders.aboveFreezeLimit("Use order slicing for this quantity"));
    }

    @Test
    void otherRefusalsDoNotRetry() {
        assertFalse(KiteOrders.aboveFreezeLimit("IP (103.197.74.10) is not allowed to place orders for this app."));
        assertFalse(KiteOrders.aboveFreezeLimit("Insufficient funds. Required margin is 95000"));
        assertFalse(KiteOrders.aboveFreezeLimit(null));
    }
}
