package com.cityhospital.billing.outbox;

import java.time.Duration;
import java.util.Optional;
import java.util.random.RandomGenerator;

/**
 * Exponential backoff with jitter: attempt n waits between half and all of base * 2^(n-1), capped.
 * Jitter spreads retries out so a thousand clients that failed together don't all retry together.
 * A Retry-After from HPG (429/503) is respected when it asks for longer.
 */
public final class Backoff {

    private Backoff() {
    }

    public static Duration next(int attempt, Duration base, Duration max, Optional<Duration> retryAfter,
            RandomGenerator random) {
        long exp = base.toMillis() << Math.min(Math.max(attempt - 1, 0), 20);
        long capped = Math.min(exp, max.toMillis());
        long jittered = capped / 2 + (capped / 2 == 0 ? 0 : random.nextLong(capped / 2 + 1));
        long wait = Math.max(jittered, retryAfter.map(Duration::toMillis).orElse(0L));
        return Duration.ofMillis(Math.min(wait, Math.max(max.toMillis(), retryAfter.map(Duration::toMillis).orElse(0L))));
    }
}
