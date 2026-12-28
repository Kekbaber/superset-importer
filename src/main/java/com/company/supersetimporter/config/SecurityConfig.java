package com.company.supersetimporter.config;

import com.company.supersetimporter.service.LoginAttemptService;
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

import java.util.LinkedHashMap;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Value("${importer.username:admin}")
    private String username;

    @Value("${importer.password:admin}")
    private String password;

    @Value("${importer.remember-me-key:superset-importer-remember-key}")
    private String rememberMeKey;

    @Value("${importer.remember-me-days:30}")
    private int rememberMeDays;

    private final LoginAttemptService attempts;
    private final LoginRateLimitFilter rateLimitFilter;

    public SecurityConfig(LoginAttemptService attempts, LoginRateLimitFilter rateLimitFilter) {
        this.attempts = attempts;
        this.rateLimitFilter = rateLimitFilter;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public UserDetailsService userDetailsService() {
        return new InMemoryUserDetailsManager(
                User.withUsername(username)
                        .password(passwordEncoder().encode(password))
                        .roles("ADMIN")
                        .build());
    }

    /**
     * Persistent remember-me cookie: when the HTTP session expires, the next
     * request is transparently re-authenticated from this cookie.
     */
    @Bean
    public RememberMeServices rememberMeServices(UserDetailsService userDetailsService) {
        TokenBasedRememberMeServices services = new TokenBasedRememberMeServices(rememberMeKey, userDetailsService);
        services.setAlwaysRemember(true);
        services.setTokenValiditySeconds(rememberMeDays * 24 * 3600);
        services.setCookieName("SUPERSET_IMPORTER_REMEMBER");
        services.setParameter("remember-me");
        return services;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http, RememberMeServices rememberMeServices) throws Exception {
        CsrfTokenRequestAttributeHandler handler = new CsrfTokenRequestAttributeHandler();
        handler.setCsrfRequestAttributeName(null);

        AuthenticationSuccessHandler successHandler = (request, response, authentication) -> {
            attempts.loginSucceeded(LoginRateLimitFilter.clientIp(request));
            response.sendRedirect("/");
        };
        AuthenticationFailureHandler failureHandler = (request, response, exception) -> {
            attempts.loginFailed(LoginRateLimitFilter.clientIp(request));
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
                        .requestMatchers("/login.html", "/login", "/error").permitAll()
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
