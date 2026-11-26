package com.kitedash.auth;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    public record SessionRequest(String requestToken) {}

    private final AuthService auth;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    /** Browser navigation: sends the user to Zerodha's login page. */
    @GetMapping("/login")
    public ResponseEntity<Void> login() {
        try {
            return redirect(auth.loginUrl());
        } catch (RuntimeException e) {
            return redirect("/?error=" + enc(e.getMessage()));
        }
    }

    /** Set this as the Redirect URL of your Kite app. Zerodha calls it after login with the request token. */
    @GetMapping("/callback")
    public ResponseEntity<Void> callback(@RequestParam(name = "status", required = false) String status,
                                         @RequestParam(name = "request_token", required = false) String requestToken) {
        if (!"success".equalsIgnoreCase(status) || requestToken == null) {
            return redirect("/?error=" + enc("Zerodha sign-in was cancelled or did not complete."));
        }
        try {
            auth.login(requestToken);
            return redirect("/dashboard.html");
        } catch (RuntimeException e) {
            return redirect("/?error=" + enc(e.getMessage()));
        }
    }

    /** Fallback when you would rather paste the token yourself. */
    @PostMapping("/session")
    public AuthService.Status session(@RequestBody SessionRequest body) {
        auth.login(body.requestToken());
        return auth.status();
    }

    @GetMapping("/status")
    public AuthService.Status status() {
        return auth.status();
    }

    @PostMapping("/logout")
    public AuthService.Status logout() {
        auth.logout();
        return auth.status();
    }

    private static ResponseEntity<Void> redirect(String url) {
        return ResponseEntity.status(302).header("Location", url).build();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "Sign-in failed" : s, StandardCharsets.UTF_8);
    }
}
