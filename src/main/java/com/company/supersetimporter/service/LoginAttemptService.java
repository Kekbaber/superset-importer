package com.company.supersetimporter.service;

import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Simple in-memory brute-force protection for the login form: after
 * {@value #MAX_ATTEMPTS} failed attempts within {@link #WINDOW} an IP is
 * blocked for {@link #BLOCK}.
 */
@Service
public class LoginAttemptService {

    private static final int MAX_ATTEMPTS = 10;
    private static final Duration WINDOW = Duration.ofMinutes(5);
    private static final Duration BLOCK = Duration.ofMinutes(15);

    private final ConcurrentHashMap<String, Deque<Instant>> failures = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Instant> blockedUntil = new ConcurrentHashMap<>();

    public synchronized boolean isBlocked(String key) {
        Instant until = blockedUntil.get(key);
        if (until == null) {
            return false;
        }
        if (Instant.now().isAfter(until)) {
            blockedUntil.remove(key);
            failures.remove(key);
            return false;
        }
        return true;
    }

    public synchronized void loginFailed(String key) {
        Instant now = Instant.now();
        Deque<Instant> q = failures.computeIfAbsent(key, k -> new ArrayDeque<>());
        q.addLast(now);
        while (!q.isEmpty() && q.peekFirst().isBefore(now.minus(WINDOW))) {
            q.removeFirst();
        }
        if (q.size() >= MAX_ATTEMPTS) {
            blockedUntil.put(key, now.plus(BLOCK));
            failures.remove(key);
        }
    }

    public synchronized void loginSucceeded(String key) {
        failures.remove(key);
        blockedUntil.remove(key);
    }
}
