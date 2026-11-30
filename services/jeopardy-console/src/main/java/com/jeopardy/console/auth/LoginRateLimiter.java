package com.jeopardy.console.auth;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Thread-safe sliding-window brute-force rate limiter for {@code POST /api/v1/auth/login},
 * keyed strictly by {@code request.getRemoteAddr()} + normalized username (never trusting
 * spoofable {@code X-Forwarded-For} headers) with bounded eviction so heap usage stays capped.
 */
@Component
public class LoginRateLimiter {

    public static final int DEFAULT_MAX_FAILURES = 10;
    public static final Duration DEFAULT_WINDOW = Duration.ofMinutes(5);
    public static final int DEFAULT_MAX_ENTRIES = 10_000;

    private final int maxFailures;
    private final long windowMillis;
    private final int maxEntries;
    private final Clock clock;
    private final ConcurrentHashMap<String, AttemptWindow> attempts = new ConcurrentHashMap<>();

    @Autowired
    public LoginRateLimiter() {
        this(DEFAULT_MAX_FAILURES, DEFAULT_WINDOW, DEFAULT_MAX_ENTRIES, Clock.systemUTC());
    }

    public LoginRateLimiter(int maxFailures, Duration window, int maxEntries, Clock clock) {
        if (maxFailures <= 0) {
            throw new IllegalArgumentException("maxFailures must be positive");
        }
        if (window == null || window.isNegative() || window.isZero()) {
            throw new IllegalArgumentException("window must be positive");
        }
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("maxEntries must be positive");
        }
        if (clock == null) {
            throw new IllegalArgumentException("clock must not be null");
        }
        this.maxFailures = maxFailures;
        this.windowMillis = window.toMillis();
        this.maxEntries = maxEntries;
        this.clock = clock;
    }

    public record RateLimitResult(boolean allowed, long retryAfterSeconds, int remainingAttempts) {
        static RateLimitResult permit(int remainingAttempts) {
            return new RateLimitResult(true, 0L, Math.max(0, remainingAttempts));
        }

        static RateLimitResult block(long retryAfterSeconds) {
            return new RateLimitResult(false, Math.max(1L, retryAfterSeconds), 0);
        }
    }

    private static final class AttemptWindow {
        private final Deque<Long> failureTimestampsMs = new ArrayDeque<>();
        private long lastSeenMs;

        void prune(long cutoffMs) {
            Long first;
            while ((first = failureTimestampsMs.peekFirst()) != null && first <= cutoffMs) {
                failureTimestampsMs.removeFirst();
            }
        }

        void addFailure(long nowMs, long cutoffMs) {
            prune(cutoffMs);
            failureTimestampsMs.addLast(nowMs);
            this.lastSeenMs = nowMs;
        }

        int size() {
            return failureTimestampsMs.size();
        }

        boolean isEmpty() {
            return failureTimestampsMs.isEmpty();
        }

        Long oldestTimestampMs() {
            return failureTimestampsMs.peekFirst();
        }

        long getLastSeenMs() {
            return lastSeenMs;
        }
    }

    public RateLimitResult checkAllowed(String remoteAddr, String username) {
        String key = buildKey(remoteAddr, username);
        long now = clock.millis();
        long cutoff = now - windowMillis;

        long[] holder = new long[] {-1L, maxFailures}; // [retryAfterSec (-1 means allowed), remaining]
        attempts.computeIfPresent(key, (k, w) -> {
            w.prune(cutoff);
            if (w.isEmpty()) {
                return null;
            }
            int count = w.size();
            if (count >= maxFailures) {
                Long oldest = w.oldestTimestampMs();
                long waitMs = oldest != null ? Math.max(1_000L, (oldest + windowMillis) - now) : windowMillis;
                holder[0] = (waitMs + 999L) / 1_000L;
                holder[1] = 0L;
            } else {
                holder[0] = -1L;
                holder[1] = maxFailures - count;
            }
            return w;
        });

        if (holder[0] >= 0L) {
            return RateLimitResult.block(holder[0]);
        }
        return RateLimitResult.permit((int) holder[1]);
    }

    public void recordFailure(String remoteAddr, String username) {
        String key = buildKey(remoteAddr, username);
        long now = clock.millis();
        long cutoff = now - windowMillis;

        if (!attempts.containsKey(key) && attempts.size() >= maxEntries) {
            evictBounded(cutoff);
        }

        attempts.compute(key, (k, existing) -> {
            AttemptWindow window = existing != null ? existing : new AttemptWindow();
            window.addFailure(now, cutoff);
            return window;
        });
    }

    public void recordSuccess(String remoteAddr, String username) {
        attempts.remove(buildKey(remoteAddr, username));
    }

    int trackedKeyCount() {
        return attempts.size();
    }

    private void evictBounded(long cutoffMs) {
        // Pass 1: Remove expired buckets safely under per-key atomic computeIfPresent.
        for (String existingKey : attempts.keySet()) {
            attempts.computeIfPresent(existingKey, (k, w) -> {
                w.prune(cutoffMs);
                return (w.isEmpty() || w.getLastSeenMs() <= cutoffMs) ? null : w;
            });
        }

        // Pass 2: If still at capacity under high-cardinality attack, shed entries to stay strictly bounded.
        int targetSize = Math.max(0, maxEntries - Math.max(1, maxEntries / 10));
        if (attempts.size() >= maxEntries) {
            for (String existingKey : attempts.keySet()) {
                if (attempts.size() <= targetSize) {
                    break;
                }
                attempts.remove(existingKey);
            }
        }
    }

    private static String buildKey(String remoteAddr, String username) {
        String normalizedIp = (remoteAddr == null || remoteAddr.isBlank())
                ? "unknown"
                : remoteAddr.trim().toLowerCase(Locale.ROOT);
        String normalizedUser = (username == null || username.isBlank())
                ? "unknown"
                : username.trim().toLowerCase(Locale.ROOT);
        return normalizedIp + "|" + normalizedUser;
    }
}
