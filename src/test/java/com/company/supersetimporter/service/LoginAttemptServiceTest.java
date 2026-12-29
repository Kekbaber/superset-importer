package com.company.supersetimporter.service;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoginAttemptServiceTest {

    @Test
    void blocksAfterMaxAttemptsAndUnblocksLater() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        LoginAttemptService attempts = new LoginAttemptService(now::get);

        for (int i = 0; i < 10; i++) {
            attempts.loginFailed("ip:1.2.3.4");
        }
        assertTrue(attempts.isBlocked("ip:1.2.3.4"));
        assertFalse(attempts.isBlocked("ip:1.2.3.5"));

        now.set(now.get().plus(Duration.ofMinutes(16)));
        assertFalse(attempts.isBlocked("ip:1.2.3.4"));
    }

    @Test
    void staleFailuresAreCleanedUp() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
        LoginAttemptService attempts = new LoginAttemptService(now::get);

        attempts.loginFailed("ip:1.1.1.1");
        attempts.loginFailed("ip:2.2.2.2");
        assertEquals(2, attempts.trackedKeys());

        now.set(now.get().plus(Duration.ofMinutes(10)));
        attempts.loginFailed("ip:3.3.3.3");
        assertEquals(1, attempts.trackedKeys());
    }

    @Test
    void mapSizeIsBounded() {
        LoginAttemptService attempts = new LoginAttemptService();
        for (int i = 0; i < LoginAttemptService.MAX_KEYS + 50; i++) {
            attempts.loginFailed("ip:10.0.0." + i);
        }
        assertTrue(attempts.trackedKeys() <= LoginAttemptService.MAX_KEYS,
                "tracked keys: " + attempts.trackedKeys());
    }
}
