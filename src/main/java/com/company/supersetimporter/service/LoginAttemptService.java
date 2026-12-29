package com.company.supersetimporter.service;

import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.function.Supplier;

/**
 * In-memory brute-force protection for the login form: after
 * {@value #MAX_ATTEMPTS} failed attempts within {@link #WINDOW} a key (IP or
 * username) is blocked for {@link #BLOCK}. Old entries are cleaned up
 * periodically and the maps are bounded by {@link #MAX_KEYS}.
 */
@Service
public class LoginAttemptService {

    static final int MAX_ATTEMPTS = 10;
    static final Duration WINDOW = Duration.ofMinutes(5);
    static final Duration BLOCK = Duration.ofMinutes(15);
    static final int MAX_KEYS = 10_000;
    private static final Duration CLEANUP_INTERVAL = Duration.ofMinutes(1);

    private final Supplier<Instant> clock;
    private final Map<String, Deque<Instant>> failures = new HashMap<>();
    private final Map<String, Instant> blockedUntil = new HashMap<>();
    private Instant lastCleanup;

    public LoginAttemptService() {
        this(Instant::now);
    }

    LoginAttemptService(Supplier<Instant> clock) {
        this.clock = clock;
        this.lastCleanup = clock.get().minus(CLEANUP_INTERVAL);
    }

    public synchronized boolean isBlocked(String key) {
        Instant now = clock.get();
        cleanupExpired(now);
        Instant until = blockedUntil.get(key);
        if (until == null) {
            return false;
        }
        if (!until.isAfter(now)) {
            blockedUntil.remove(key);
            failures.remove(key);
            return false;
        }
        return true;
    }

    public synchronized void loginFailed(String key) {
        Instant now = clock.get();
        cleanupExpired(now);
        if (!failures.containsKey(key) && failures.size() >= MAX_KEYS) {
            cleanupExpiredNow(now);
            if (!failures.containsKey(key) && failures.size() >= MAX_KEYS) {
                evictOne(failures);
            }
        }
        if (!blockedUntil.containsKey(key) && blockedUntil.size() >= MAX_KEYS) {
            cleanupExpiredNow(now);
            if (!blockedUntil.containsKey(key) && blockedUntil.size() >= MAX_KEYS) {
                evictOne(blockedUntil);
            }
        }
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

    private void cleanupExpired(Instant now) {
        if (now.isBefore(lastCleanup.plus(CLEANUP_INTERVAL))) {
            return;
        }
        cleanupExpiredNow(now);
    }

    private void cleanupExpiredNow(Instant now) {
        lastCleanup = now;
        Instant cutoff = now.minus(WINDOW);
        Iterator<Map.Entry<String, Deque<Instant>>> it = failures.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Deque<Instant>> e = it.next();
            Deque<Instant> q = e.getValue();
            while (!q.isEmpty() && q.peekFirst().isBefore(cutoff)) {
                q.removeFirst();
            }
            if (q.isEmpty()) {
                it.remove();
            }
        }
        blockedUntil.entrySet().removeIf(e -> !e.getValue().isAfter(now));
    }

    private static <K, V> void evictOne(Map<K, V> map) {
        Iterator<K> it = map.keySet().iterator();
        if (it.hasNext()) {
            it.next();
            it.remove();
        }
    }

    synchronized int trackedKeys() {
        return failures.size() + blockedUntil.size();
    }
}
