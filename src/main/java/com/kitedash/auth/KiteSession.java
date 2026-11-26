package com.kitedash.auth;

import com.kitedash.common.Errors;
import com.kitedash.common.Events;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.TokenException;
import com.zerodhatech.models.User;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * Holds today's Kite session and is the single gateway for every Kite REST call.
 * KiteException extends Throwable (not Exception) in the SDK, so it is translated here once.
 */
@Component
public class KiteSession {
    private static final Logger log = LoggerFactory.getLogger(KiteSession.class);

    public enum State { LOGGED_OUT, ACTIVE, EXPIRED }

    @FunctionalInterface
    public interface KiteCall<T> {
        T run(KiteConnect kite) throws KiteException, IOException;
    }

    private final ApplicationEventPublisher events;
    private volatile KiteConnect kite;
    private volatile State state = State.LOGGED_OUT;
    private volatile String userId = "";
    private volatile String userName = "";
    private volatile long loginAt;

    public KiteSession(ApplicationEventPublisher events) {
        this.events = events;
    }

    public synchronized void activate(KiteConnect kite, User user) {
        this.kite = kite;
        this.userId = user.userId == null ? "" : user.userId;
        this.userName = user.userName == null ? "" : user.userName;
        this.loginAt = System.currentTimeMillis();
        this.state = State.ACTIVE;
    }

    public synchronized void end(State next, String reason) {
        if (state != State.ACTIVE) return;
        state = next;
        kite = null;
        log.info("Session ended: {}", reason);
        events.publishEvent(new Events.SessionEnded(reason));
    }

    /** Called by the SDK when Kite reports an invalid or expired token. */
    public void expireFromHook() {
        end(State.EXPIRED, "Kite session expired");
    }

    public <T> T call(KiteCall<T> call) {
        KiteConnect k = kite;
        if (k == null || state != State.ACTIVE) throw new Errors.NotLoggedIn();
        try {
            return call.run(k);
        } catch (TokenException e) {
            end(State.EXPIRED, "Kite rejected the access token");
            throw new Errors.KiteApi(e.message, e.code);
        } catch (KiteException e) {
            throw new Errors.KiteApi(e.message, e.code);
        } catch (IOException e) {
            throw new Errors.KiteApi("Network error talking to Kite: " + e.getMessage(), 503);
        }
    }

    public boolean isActive()      { return state == State.ACTIVE; }
    public State state()           { return state; }
    public String userId()         { return userId; }
    public String userName()       { return userName; }
    public long loginAt()          { return loginAt; }

    public String accessToken() {
        KiteConnect k = kite;
        return k == null ? null : k.getAccessToken();
    }

    public String apiKey() {
        KiteConnect k = kite;
        return k == null ? null : k.getApiKey();
    }
}
