package com.kitedash.market;

import com.kitedash.common.Errors;

/** The two indices shown in the option chain. */
public enum Index {
    NIFTY("NIFTY", "NFO", "NSE", "NIFTY 50"),
    SENSEX("SENSEX", "BFO", "BSE", "SENSEX"),
    BANKNIFTY("BANKNIFTY", "NFO", "NSE", "NIFTY BANK");

    /** The indices shown in the live option-chain tab. BANKNIFTY is used by the analysis features only. */
    public static final java.util.List<Index> CHAIN = java.util.List.of(NIFTY, SENSEX);

    /** Underlying name as it appears in the instruments dump. */
    public final String underlying;
    /** Derivatives exchange that lists the options. */
    public final String optionsExchange;
    public final String spotExchange;
    public final String spotSymbol;

    Index(String underlying, String optionsExchange, String spotExchange, String spotSymbol) {
        this.underlying = underlying;
        this.optionsExchange = optionsExchange;
        this.spotExchange = spotExchange;
        this.spotSymbol = spotSymbol;
    }

    public long spotToken(com.kitedash.config.AppProperties.Market m) {
        return switch (this) {
            case NIFTY -> m.niftyToken();
            case SENSEX -> m.sensexToken();
            case BANKNIFTY -> m.bankniftyToken();
        };
    }

    /** Key understood by the Kite quote API, for example "NSE:NIFTY 50". */
    public String spotKey() {
        return spotExchange + ":" + spotSymbol;
    }

    public static Index parse(String s) {
        try {
            return valueOf(s.trim().toUpperCase());
        } catch (RuntimeException e) {
            throw new Errors.BadRequest("Unknown index: " + s);
        }
    }
}
