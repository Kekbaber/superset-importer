package com.company.supersetimporter.config;

import com.company.supersetimporter.service.LoginAttemptService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Rejects POST /login from an IP that is temporarily blocked after too many
 * failed login attempts (HTTP 429).
 */
@Component
public class LoginRateLimitFilter extends OncePerRequestFilter {

    private final LoginAttemptService attempts;

    public LoginRateLimitFilter(LoginAttemptService attempts) {
        this.attempts = attempts;
    }

    public static String clientIp(HttpServletRequest request) {
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            return xff.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        boolean isLoginPost = "POST".equalsIgnoreCase(request.getMethod())
                && "/login".equals(request.getServletPath());
        if (isLoginPost && attempts.isBlocked(clientIp(request))) {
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
        filterChain.doFilter(request, response);
    }
}
