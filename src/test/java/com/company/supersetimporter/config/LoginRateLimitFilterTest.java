package com.company.supersetimporter.config;

import com.company.supersetimporter.service.LoginAttemptService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
}
