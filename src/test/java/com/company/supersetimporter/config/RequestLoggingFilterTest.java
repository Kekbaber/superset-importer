package com.company.supersetimporter.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RequestLoggingFilterTest {

    @Test
    void masksSensitiveQueryParameters() {
        String out = RequestLoggingFilter.sanitizeQuery(
                "since=3&access_token=abc&password=secret&x=1");
        assertEquals("since=3&access_token=***&password=***&x=1", out);
        assertFalse(out.contains("abc"));
        assertFalse(out.contains("secret"));
    }

    @Test
    void boundsQueryLength() {
        String out = RequestLoggingFilter.sanitizeQuery("a=" + "x".repeat(2000));
        assertTrue(out.length() < 600, "length: " + out.length());
        assertTrue(out.endsWith("...(truncated)"));
    }
}
