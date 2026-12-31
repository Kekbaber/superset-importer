package com.company.supersetimporter.config;

import com.company.supersetimporter.service.AtomicFile;
import com.company.supersetimporter.service.LoginAttemptService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.security.web.authentication.DelegatingAuthenticationEntryPoint;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.authentication.RememberMeServices;
import org.springframework.security.web.authentication.rememberme.TokenBasedRememberMeServices;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.util.matcher.RequestMatcher;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private static final Logger LOGGER = LoggerFactory.getLogger(SecurityConfig.class);

    @Value("${importer.username:admin}")
    private String username;

    @Value("${importer.password:admin}")
    private String password;

    @Value("${importer.remember-me-key:}")
    private String rememberMeKey;

    @Value("${importer.remember-key-file:./data/remember.key}")
    private String rememberKeyFile;

    @Value("${importer.remember-me-days:30}")
    private int rememberMeDays;

    @Value("${importer.auth-hash-file:./data/auth.hash}")
    private String authHashFile;

    private final LoginAttemptService attempts;
    private final LoginRateLimitFilter rateLimitFilter;

    public SecurityConfig(LoginAttemptService attempts, LoginRateLimitFilter rateLimitFilter) {
        this.attempts = attempts;
        this.rateLimitFilter = rateLimitFilter;
    }

    @jakarta.annotation.PostConstruct
    void warnAboutDefaultCredentials() {
        if ("admin".equals(password)) {
            LOGGER.warn("SECURITY WARNING: default login password 'admin' is enabled for user '{}'. "
                    + "Set IMPORTER_USERNAME and IMPORTER_PASSWORD before exposing the service.",
                    username);
        }
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public UserDetailsService userDetailsService() {
        return new InMemoryUserDetailsManager(
                User.withUsername(username)
                        .password(resolvePasswordHash())
                        .roles("ADMIN")
                        .build());
    }

    /**
     * Stable BCrypt hash of the login password. BCrypt would produce a new hash
     * on every startup (random salt), which would invalidate remember-me cookies
     * after a container restart. The hash is persisted in ./data/auth.hash and
     * re-generated if the configured password changes.
     */
    private String resolvePasswordHash() {
        Path path = Path.of(authHashFile).toAbsolutePath().normalize();
        try {
            if (Files.exists(path)) {
                String stored = Files.readString(path).trim();
                if (!stored.isEmpty() && passwordEncoder().matches(password, stored)) {
                    return stored;
                }
            }
            String hash = passwordEncoder().encode(password);
            AtomicFile.write(path, hash);
            return hash;
        } catch (IOException e) {
            throw new RuntimeException("cannot resolve password hash: " + e.getMessage(), e);
        }
    }

    /**
     * Persistent remember-me cookie: when the HTTP session expires, the next
     * request is transparently re-authenticated from this cookie.
     */
    @Bean
    public RememberMeServices rememberMeServices(UserDetailsService userDetailsService) {
        TokenBasedRememberMeServices services = new TokenBasedRememberMeServices(
                resolveRememberKey(), userDetailsService);
        services.setAlwaysRemember(true);
        services.setTokenValiditySeconds(rememberMeDays * 24 * 3600);
        services.setCookieName("SUPERSET_IMPORTER_REMEMBER");
        services.setParameter("remember-me");
        return services;
    }

    /**
     * Key for signing remember-me cookies: IMPORTER_REMEMBER_KEY if configured,
     * otherwise a random key generated once and kept in ./data/remember.key.
     */
    private String resolveRememberKey() {
        if (rememberMeKey != null && !rememberMeKey.isBlank()) {
            return rememberMeKey.trim();
        }
        Path path = Path.of(rememberKeyFile).toAbsolutePath().normalize();
        try {
            if (Files.exists(path)) {
                String key = Files.readString(path).trim();
                if (!key.isEmpty()) {
                    return key;
                }
            }
            byte[] bytes = new byte[32];
            new java.security.SecureRandom().nextBytes(bytes);
            String key = java.util.Base64.getEncoder().encodeToString(bytes);
            AtomicFile.write(path, key);
            return key;
        } catch (IOException e) {
            throw new RuntimeException("cannot resolve remember-me key: " + e.getMessage(), e);
        }
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http, RememberMeServices rememberMeServices) throws Exception {
        CsrfTokenRequestAttributeHandler handler = new CsrfTokenRequestAttributeHandler();
        handler.setCsrfRequestAttributeName(null);

        AuthenticationSuccessHandler successHandler = (request, response, authentication) -> {
            String ip = rateLimitFilter.clientIp(request);
            attempts.loginSucceeded(LoginRateLimitFilter.ipKey(ip));
            String user = LoginRateLimitFilter.username(request);
            if (user != null) {
                attempts.loginSucceeded(LoginRateLimitFilter.userKey(user));
            }
            response.sendRedirect("/");
        };
        AuthenticationFailureHandler failureHandler = (request, response, exception) -> {
            String ip = rateLimitFilter.clientIp(request);
            attempts.loginFailed(LoginRateLimitFilter.ipKey(ip));
            String user = LoginRateLimitFilter.username(request);
            if (user != null) {
                attempts.loginFailed(LoginRateLimitFilter.userKey(user));
            }
            response.sendRedirect("/login.html?error");
        };

        // Unauthenticated API calls get 401 JSON (frontend can react); page
        // requests are redirected to the login page.
        AuthenticationEntryPoint apiEntryPoint = (request, response, ex) -> {
            response.setStatus(401);
            response.setContentType("application/json");
            response.setCharacterEncoding("UTF-8");
            response.getWriter().write("{\"error\":\"unauthorized\"}");
        };
        LinkedHashMap<RequestMatcher, AuthenticationEntryPoint> entryPoints = new LinkedHashMap<>();
        entryPoints.put(request -> request.getRequestURI() != null
                && request.getRequestURI().startsWith("/api/"), apiEntryPoint);
        DelegatingAuthenticationEntryPoint entryPoint = new DelegatingAuthenticationEntryPoint(entryPoints);
        entryPoint.setDefaultEntryPoint(new LoginUrlAuthenticationEntryPoint("/login.html"));

        http
                .csrf(csrf -> csrf
                        .csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                        .csrfTokenRequestHandler(handler))
                .exceptionHandling(ex -> ex.authenticationEntryPoint(entryPoint))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/login.html", "/login", "/error", "/assets/**").permitAll()
                        .anyRequest().authenticated())
                .formLogin(form -> form
                        .loginPage("/login.html")
                        .loginProcessingUrl("/login")
                        .successHandler(successHandler)
                        .failureHandler(failureHandler)
                        .permitAll())
                .rememberMe(rm -> rm.rememberMeServices(rememberMeServices))
                .logout(logout -> logout
                        .logoutUrl("/logout")
                        .logoutSuccessUrl("/login.html")
                        .addLogoutHandler(new org.springframework.security.web.authentication.logout.CookieClearingLogoutHandler(
                                "SUPERSET_IMPORTER_REMEMBER"))
                        .permitAll())
                .addFilterBefore(rateLimitFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }
}
