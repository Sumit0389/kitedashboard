package com.kitedash.auth;

import com.kitedash.common.Errors;
import com.kitedash.common.Events;
import com.kitedash.config.AppProperties;
import com.zerodhatech.kiteconnect.KiteConnect;
import com.zerodhatech.kiteconnect.kitehttp.exceptions.KiteException;
import com.zerodhatech.models.User;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class AuthService {
    private static final Pattern TOKEN_IN_URL = Pattern.compile("request_token=([A-Za-z0-9]+)");
    private static final Pattern BARE_TOKEN = Pattern.compile("^[A-Za-z0-9]{10,}$");

    public record Status(String state, boolean configured, String userId, String userName, long loginAt) {}

    private final AppProperties props;
    private final KiteSession session;
    private final ApplicationEventPublisher events;

    public AuthService(AppProperties props, KiteSession session, ApplicationEventPublisher events) {
        this.props = props;
        this.session = session;
        this.events = events;
    }

    public boolean configured() {
        return props.kite().configured();
    }

    /** URL of Zerodha's login page. Zerodha redirects back to the redirect URL registered on your Kite app. */
    public String loginUrl() {
        requireConfigured();
        return new KiteConnect(props.kite().apiKey()).getLoginURL();
    }

    /** Accepts a bare request_token or the full redirect URL pasted from the browser. */
    public synchronized void login(String input) {
        requireConfigured();
        String token = extractToken(input);

        KiteConnect kite = new KiteConnect(props.kite().apiKey());
        User user;
        try {
            user = kite.generateSession(token, props.kite().apiSecret());
        } catch (KiteException e) {
            throw new Errors.KiteApi(e.message, e.code);
        } catch (IOException e) {
            throw new Errors.KiteApi("Network error talking to Kite: " + e.getMessage(), 503);
        }

        kite.setAccessToken(user.accessToken);
        kite.setPublicToken(user.publicToken);
        kite.setUserId(user.userId);
        kite.setSessionExpiryHook(session::expireFromHook);

        session.end(KiteSession.State.LOGGED_OUT, "Replaced by a new login");
        session.activate(kite, user);
        events.publishEvent(new Events.SessionStarted());
    }

    public synchronized void logout() {
        if (!session.isActive()) return;
        try {
            session.call(KiteConnect::invalidateAccessToken);
        } catch (RuntimeException ignored) {
            // the local session is closed either way
        }
        session.end(KiteSession.State.LOGGED_OUT, "Signed out");
    }

    public Status status() {
        return new Status(session.state().name(), configured(), session.userId(), session.userName(), session.loginAt());
    }

    static String extractToken(String input) {
        if (input == null || input.isBlank()) throw new Errors.BadRequest("Paste the request token or the redirect URL.");
        String s = input.trim();
        Matcher m = TOKEN_IN_URL.matcher(s);
        if (m.find()) return m.group(1);
        if (BARE_TOKEN.matcher(s).matches()) return s;
        throw new Errors.BadRequest("That does not look like a request token.");
    }

    private void requireConfigured() {
        if (!configured()) {
            throw new Errors.BadRequest("Set KITE_API_KEY and KITE_API_SECRET, then restart the app.");
        }
    }
}
