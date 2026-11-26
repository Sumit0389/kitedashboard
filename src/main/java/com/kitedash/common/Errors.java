package com.kitedash.common;

/** Unchecked application errors. The web layer maps each one to an HTTP status. */
public final class Errors {
    private Errors() {}

    public static class NotLoggedIn extends RuntimeException {
        public NotLoggedIn() { super("Not signed in. Sign in with Zerodha first."); }
    }

    public static class KiteApi extends RuntimeException {
        public final int code;
        public KiteApi(String message, int code) {
            super(message == null || message.isBlank() ? "Kite API error" : message);
            this.code = code;
        }
    }

    public static class BadRequest extends RuntimeException {
        public BadRequest(String message) { super(message); }
    }

    public static class Conflict extends RuntimeException {
        public Conflict(String message) { super(message); }
    }
}
