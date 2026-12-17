package com.caseware.updates.fanout;

import java.time.Duration;
import java.util.Optional;
import java.util.function.DoubleSupplier;

/**
 * Bounded exponential backoff with full jitter: delay = U(0, min(cap, base * 2^(attempt-1))), floored
 * by the downstream's Retry-After when present. Jitter spreads retries so a downstream recovering
 * from an outage is not hit by a synchronized wave.
 */
public final class BackoffPolicy {
    private final Duration base;
    private final Duration cap;
    private final DoubleSupplier random;

    public BackoffPolicy(Duration base, Duration cap, DoubleSupplier random) {
        if (base.isNegative() || base.isZero() || cap.compareTo(base) < 0) {
            throw new IllegalArgumentException("require 0 < base <= cap");
        }
        this.base = base;
        this.cap = cap;
        this.random = random;
    }

    /** @param attempt 1-based attempt that just failed */
    public Duration delayAfter(int attempt, Optional<Duration> retryAfter) {
        int exponent = Math.min(Math.max(attempt - 1, 0), 30);
        long ceilingMillis = Math.min(cap.toMillis(), base.toMillis() * (1L << exponent));
        long jittered = (long) (random.getAsDouble() * ceilingMillis);
        long floor = retryAfter.map(Duration::toMillis).orElse(0L);
        return Duration.ofMillis(Math.min(cap.toMillis(), Math.max(jittered, floor)));
    }
}
