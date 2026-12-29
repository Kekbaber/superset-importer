package com.company.supersetimporter.config;

import com.company.supersetimporter.service.LoginAttemptService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Rejects POST /login from an IP (or for a username) that is temporarily
 * blocked after too many failed login attempts (HTTP 429).
 */
@Component
public class LoginRateLimitFilter extends OncePerRequestFilter {

    private final LoginAttemptService attempts;
    private final List<IpRange> trustedProxies;

    public LoginRateLimitFilter(LoginAttemptService attempts,
                                @Value("${importer.trusted-proxies:}") String trustedProxies) {
        this.attempts = attempts;
        this.trustedProxies = parseRanges(trustedProxies);
    }

    /**
     * Client IP: X-Forwarded-For is honored only when the direct peer
     * (remoteAddr) is one of the configured trusted proxies. Entries are read
     * right-to-left so a client-supplied prefix cannot spoof the address.
     */
    public String clientIp(HttpServletRequest request) {
        String remote = request.getRemoteAddr();
        String xff = request.getHeader("X-Forwarded-For");
        if (xff == null || xff.isBlank() || !isTrusted(remote)) {
            return remote;
        }
        String[] parts = xff.split(",");
        for (int i = parts.length - 1; i >= 0; i--) {
            String candidate = parts[i].trim();
            if (candidate.isEmpty() || parseLiteral(candidate) == null) {
                continue;
            }
            if (!isTrusted(candidate)) {
                return candidate;
            }
        }
        for (String part : parts) {
            String candidate = part.trim();
            if (!candidate.isEmpty() && parseLiteral(candidate) != null) {
                return candidate;
            }
        }
        return remote;
    }

    public static String username(HttpServletRequest request) {
        String username = request.getParameter("username");
        if (username == null) {
            return null;
        }
        String trimmed = username.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    public static String ipKey(String ip) {
        return "ip:" + ip;
    }

    public static String userKey(String username) {
        return "user:" + username;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        boolean isLoginPost = "POST".equalsIgnoreCase(request.getMethod())
                && "/login".equals(request.getServletPath());
        if (isLoginPost) {
            String ip = clientIp(request);
            String user = username(request);
            boolean blocked = attempts.isBlocked(ipKey(ip))
                    || (user != null && attempts.isBlocked(userKey(user)));
            if (blocked) {
                response.setStatus(429);
                response.setContentType(MediaType.TEXT_HTML_VALUE);
                response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                response.getWriter().write("""
                        <!DOCTYPE html><html lang="ru"><head><meta charset="UTF-8"><title>Слишком много попыток</title>
                        <style>body{font-family:-apple-system,"Segoe UI",Roboto,sans-serif;background:#f4f6f9;color:#1a1f27;
                        display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0}
                        .card{background:#fff;border:1px solid #dfe3e8;border-radius:10px;padding:28px;width:360px;text-align:center}
                        a{color:#1985a0}</style></head><body><div class="card">
                        <h1 style="font-size:18px">Слишком много неудачных попыток входа</h1>
                        <p>Попробуйте снова через 15 минут.</p>
                        <a href="/login.html">На страницу входа</a>
                        </div></body></html>
                        """);
                return;
            }
        }
        filterChain.doFilter(request, response);
    }

    private boolean isTrusted(String ip) {
        byte[] bytes = parseLiteral(ip);
        if (bytes == null) {
            return false;
        }
        for (IpRange range : trustedProxies) {
            if (range.matches(bytes)) {
                return true;
            }
        }
        return false;
    }

    private static List<IpRange> parseRanges(String raw) {
        List<IpRange> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String token : raw.split(",")) {
            String s = token.trim();
            if (s.isEmpty()) {
                continue;
            }
            int slash = s.indexOf('/');
            String ip = slash >= 0 ? s.substring(0, slash).trim() : s;
            byte[] bytes = parseLiteral(ip);
            if (bytes == null) {
                continue;
            }
            int bits = bytes.length * 8;
            int prefix = bits;
            if (slash >= 0) {
                try {
                    prefix = Integer.parseInt(s.substring(slash + 1).trim());
                } catch (NumberFormatException e) {
                    continue;
                }
            }
            if (prefix < 0 || prefix > bits) {
                continue;
            }
            out.add(new IpRange(bytes, prefix));
        }
        return out;
    }

    /** Parse an IP literal without DNS lookups; returns null for invalid values. */
    private static byte[] parseLiteral(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String s = value.trim();
        if (s.indexOf(':') >= 0) {
            if (!s.matches("[0-9a-fA-F:.]+")) {
                return null;
            }
        } else {
            String[] parts = s.split("\\.", -1);
            if (parts.length != 4) {
                return null;
            }
            for (String p : parts) {
                if (p.isEmpty() || p.length() > 3 || !p.chars().allMatch(Character::isDigit)) {
                    return null;
                }
                if (Integer.parseInt(p) > 255) {
                    return null;
                }
            }
        }
        try {
            return InetAddress.getByName(s).getAddress();
        } catch (Exception e) {
            return null;
        }
    }

    private record IpRange(byte[] base, int prefix) {
        boolean matches(byte[] addr) {
            if (addr.length != base.length) {
                return false;
            }
            int full = prefix / 8;
            int rem = prefix % 8;
            for (int i = 0; i < full; i++) {
                if (addr[i] != base[i]) {
                    return false;
                }
            }
            if (rem > 0) {
                int mask = 0xFF << (8 - rem);
                if ((addr[full] & mask) != (base[full] & mask)) {
                    return false;
                }
            }
            return true;
        }
    }
}
