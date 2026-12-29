package com.company.supersetimporter.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Locale;

/** Logs each HTTP request (method, path, status) so activity is visible in container logs. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestLoggingFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger("superset-importer.access");
    private static final int MAX_QUERY_LENGTH = 500;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        try {
            filterChain.doFilter(request, response);
        } finally {
            String query = sanitizeQuery(request.getQueryString());
            String path = request.getRequestURI() + (query.isEmpty() ? "" : "?" + query);
            log.info("{} {} -> {}", request.getMethod(), path, response.getStatus());
        }
    }

    /** Mask sensitive query parameter values and bound the logged query length. */
    static String sanitizeQuery(String query) {
        if (query == null || query.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String part : query.split("&")) {
            if (part.isEmpty()) {
                continue;
            }
            String key = part;
            int eq = part.indexOf('=');
            if (eq >= 0) {
                key = part.substring(0, eq);
            }
            String lower = key.toLowerCase(Locale.ROOT);
            boolean sensitive = lower.contains("password") || lower.contains("passwd")
                    || lower.contains("token") || lower.contains("secret")
                    || lower.contains("key") || lower.contains("auth")
                    || lower.contains("session") || lower.contains("csrf")
                    || lower.contains("cookie");
            String safe = sensitive ? key + "=***" : part;
            if (sb.length() > 0) {
                sb.append('&');
            }
            sb.append(safe);
            if (sb.length() > MAX_QUERY_LENGTH) {
                return sb.substring(0, MAX_QUERY_LENGTH) + "...(truncated)";
            }
        }
        return sb.toString();
    }
}
