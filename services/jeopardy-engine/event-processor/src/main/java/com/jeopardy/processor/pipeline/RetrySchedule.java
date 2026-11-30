package com.jeopardy.processor.pipeline;

import java.time.Duration;
import java.util.List;

/**
 * When a parked correlation event is tried again (spec 003, FR-014): 2 s, 5 s, 15 s, 30 s, 1, 2, 5 and 10 minutes,
 * then every 10 minutes until the lane's retry window ends. Short steps first because the usual cause is a parent
 * process event that is a few seconds behind on another partition or topic.
 */
public final class RetrySchedule {

    private static final List<Duration> STEPS = List.of(Duration.ofSeconds(2), Duration.ofSeconds(5),
            Duration.ofSeconds(15), Duration.ofSeconds(30), Duration.ofMinutes(1), Duration.ofMinutes(2),
            Duration.ofMinutes(5), Duration.ofMinutes(10));

    private RetrySchedule() {
    }

    /** Delay before the next try, after {@code attemptsSoFar} tries (0 = the first retry after parking). */
    public static Duration delayAfter(int attemptsSoFar) {
        return STEPS.get(Math.min(Math.max(attemptsSoFar, 0), STEPS.size() - 1));
    }
}
