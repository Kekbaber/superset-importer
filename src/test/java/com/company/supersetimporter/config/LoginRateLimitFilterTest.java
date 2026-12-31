package com.company.supersetimporter.config;

import com.company.supersetimporter.service.LoginAttemptService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoginRateLimitFilterTest {

    @Test
    void spoofedXffDoesNotBypassIpBlock() throws Exception {
        LoginAttemptService attempts = new LoginAttemptService();
        for (int i = 0; i < 10; i++) {
            attempts.loginFailed("ip:10.0.0.2");
        }
        LoginRateLimitFilter filter = new LoginRateLimitFilter(attempts, "10.0.0.1");

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/login");
        request.setServletPath("/login");
        request.setRemoteAddr("10.0.0.2");
        request.addHeader("X-Forwarded-For", "203.0.113.9");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        assertEquals(429, response.getStatus());
    }

    @Test
    void xffIgnoredFromUntrustedPeer() {
        LoginRateLimitFilter filter = new LoginRateLimitFilter(new LoginAttemptService(), "10.0.0.1");
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/login");
        request.setRemoteAddr("192.168.1.50");
        request.addHeader("X-Forwarded-For", "1.2.3.4");

        assertEquals("192.168.1.50", filter.clientIp(request));
    }

    @Test
    void xffUsedFromTrustedProxyAndReadsRightToLeft() {
        LoginRateLimitFilter filter = new LoginRateLimitFilter(
                new LoginAttemptService(), "10.0.0.0/8");
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/login");
        request.setRemoteAddr("10.0.0.1");
        request.addHeader("X-Forwarded-For", "198.51.100.7, 10.0.0.1");

        assertEquals("198.51.100.7", filter.clientIp(request));
    }

    @Test
    void blockedUsernameIsRejectedFromAnotherIp() throws Exception {
        LoginAttemptService attempts = new LoginAttemptService();
        for (int i = 0; i < 10; i++) {
            attempts.loginFailed("user:admin");
        }
        LoginRateLimitFilter filter = new LoginRateLimitFilter(attempts, "");

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/login");
        request.setServletPath("/login");
        request.setRemoteAddr("10.9.9.9");
        request.addParameter("username", "admin");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        assertEquals(429, response.getStatus());
    }

    @Test
    void rateLimitPageDefaultsToRussian() throws Exception {
        MockHttpServletResponse response = blockedResponse(null);
        String html = response.getContentAsString();

        assertEquals(429, response.getStatus());
        assertTrue(html.contains("<html lang=\"ru\">"), html);
        assertTrue(html.contains("Слишком много неудачных попыток входа"), html);
        assertTrue(html.contains("Попробуйте снова через 15 минут."), html);
        assertTrue(html.contains("На страницу входа"), html);
        assertTrue(html.contains("prefers-color-scheme:dark"), html);
        assertTrue(html.contains("var(--bg)"), html);
    }

    @Test
    void rateLimitPageIsEnglishForEnglishAcceptLanguage() throws Exception {
        MockHttpServletResponse response = blockedResponse("en-US,en;q=0.9,ru;q=0.8");
        String html = response.getContentAsString();

        assertEquals(429, response.getStatus());
        assertEquals("text/html;charset=UTF-8", response.getContentType());
        assertTrue(html.contains("<html lang=\"en\">"), html);
        assertTrue(html.contains("Too many failed login attempts"), html);
        assertTrue(html.contains("Please try again in 15 minutes."), html);
        assertTrue(html.contains("Back to login"), html);
        assertTrue(html.contains("prefers-color-scheme:dark"), html);
        assertTrue(html.contains("var(--card)"), html);
        assertFalse(html.contains("Слишком много"), html);
    }

    @Test
    void rateLimitPageRespectsRankingOfRussianAndEnglish() throws Exception {
        String ru = blockedResponse("ru-RU,ru;q=0.9,en;q=0.8").getContentAsString();
        assertTrue(ru.contains("<html lang=\"ru\">"), ru);
        assertTrue(ru.contains("Попробуйте снова через 15 минут."), ru);

        String enPreferred = blockedResponse("ru;q=0.5,en;q=0.9").getContentAsString();
        assertTrue(enPreferred.contains("<html lang=\"en\">"), enPreferred);
        assertTrue(enPreferred.contains("Please try again in 15 minutes."), enPreferred);

        String ruHigher = blockedResponse("en;q=0.4,ru;q=0.8").getContentAsString();
        assertTrue(ruHigher.contains("<html lang=\"ru\">"), ruHigher);

        String unsupported = blockedResponse("de-DE,de;q=0.9").getContentAsString();
        assertTrue(unsupported.contains("<html lang=\"ru\">"), unsupported);
    }

    @Test
    void acceptLanguageParserHandlesQualityAndWildcards() {
        assertEquals("en", LoginRateLimitFilter.resolveLang("en"));
        assertEquals("en", LoginRateLimitFilter.resolveLang("en-GB,en;q=0.9"));
        assertEquals("ru", LoginRateLimitFilter.resolveLang("ru"));
        assertEquals("ru", LoginRateLimitFilter.resolveLang("*"));
        assertEquals("ru", LoginRateLimitFilter.resolveLang(null));
        assertEquals("ru", LoginRateLimitFilter.resolveLang("en;q=0"));
        assertEquals("en", LoginRateLimitFilter.resolveLang("fr-FR,fr;q=0.9,en;q=0.5"));
    }

    private static MockHttpServletResponse blockedResponse(String acceptLanguage) throws Exception {
        LoginAttemptService attempts = new LoginAttemptService();
        for (int i = 0; i < 10; i++) {
            attempts.loginFailed("ip:10.0.0.5");
        }
        LoginRateLimitFilter filter = new LoginRateLimitFilter(attempts, "");
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/login");
        request.setServletPath("/login");
        request.setRemoteAddr("10.0.0.5");
        if (acceptLanguage != null) {
            request.addHeader("Accept-Language", acceptLanguage);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, new MockFilterChain());
        return response;
    }
}
