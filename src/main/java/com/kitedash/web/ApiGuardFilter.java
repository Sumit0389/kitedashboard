package com.kitedash.web;

import com.kitedash.config.AppProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Set;

/**
 * This app can place real orders, and it has no user accounts, so it defends itself in three ways:
 * 1. Host check: only the configured local host names are served (blocks DNS-rebinding attacks).
 * 2. Origin check: a browser request coming from another website is refused.
 * 3. State-changing API calls must carry a custom header, which a foreign website cannot add without a CORS preflight.
 * The server also binds to 127.0.0.1 only (see application.yml).
 */
@Component
public class ApiGuardFilter extends OncePerRequestFilter {
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");

    private final Set<String> allowedHosts;

    public ApiGuardFilter(AppProperties props) {
        List<String> hosts = props.security().allowedHosts();
        this.allowedHosts = Set.copyOf(hosts.stream().map(String::trim).map(String::toLowerCase).toList());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {

        String host = request.getServerName() == null ? "" : request.getServerName().toLowerCase();
        if (!allowedHosts.contains(host) && !allowedHosts.contains("[" + host + "]")) {
            deny(response, "Host not allowed");
            return;
        }

        String origin = request.getHeader("Origin");
        if (origin != null && !origin.equals("null")) {
            String originHost;
            try {
                originHost = URI.create(origin).getHost();
            } catch (RuntimeException e) {
                originHost = null;
            }
            if (originHost == null || !(allowedHosts.contains(originHost.toLowerCase()) || allowedHosts.contains("[" + originHost.toLowerCase() + "]"))) {
                deny(response, "Cross-site request refused");
                return;
            }
        }

        boolean api = request.getRequestURI().startsWith("/api/");
        if (api && !SAFE_METHODS.contains(request.getMethod()) && request.getHeader("X-Requested-With") == null) {
            deny(response, "Missing X-Requested-With header");
            return;
        }
        chain.doFilter(request, response);
    }

    private static void deny(HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json");
        response.getWriter().write("{\"error\":\"" + message + "\"}");
    }
}
