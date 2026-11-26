package com.kitedash.common;

/** Application events that decouple the services from each other. */
public final class Events {
    private Events() {}

    public record SessionStarted() {}
    public record SessionEnded(String reason) {}
    public record OrderUpdated(String orderId, String status) {}
    public record PositionsRefreshed() {}
}
