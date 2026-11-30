package com.jeopardy.engineapp.retry;

import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.CanonicalEventCodec;
import com.jeopardy.engine.store.DeadLetterStore;
import com.jeopardy.engineapp.consume.EngineHandle;
import com.jeopardy.engineapp.consume.Failures;
import com.jeopardy.engineapp.ops.EngineMetrics;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.util.Date;
import java.util.List;

/**
 * Retries PROCESSING dead letters (spec 004, FR-005): 2 s, 5 s, 15 s, 30 s, 1, 2, 5, then every 10 minutes until the
 * letter's retry window ends, then PARKED. Claims are leased, so each letter is tried by one instance at a time.
 */
public final class ProcessingRetryWorker {

    private static final Logger LOG = LoggerFactory.getLogger(ProcessingRetryWorker.class);
    private static final List<Duration> STEPS = List.of(Duration.ofSeconds(2), Duration.ofSeconds(5),
            Duration.ofSeconds(15), Duration.ofSeconds(30), Duration.ofMinutes(1), Duration.ofMinutes(2),
            Duration.ofMinutes(5), Duration.ofMinutes(10));

    private final DeadLetterStore letters;
    private final EngineHandle engine;
    private final EngineMetrics metrics;
    private final Clock clock;
    private final long leaseMs;
    private final int batchSize;

    public ProcessingRetryWorker(DeadLetterStore letters, EngineHandle engine, EngineMetrics metrics, Clock clock,
                                 long leaseMs, int batchSize) {
        this.letters = letters;
        this.engine = engine;
        this.metrics = metrics;
        this.clock = clock;
        this.leaseMs = leaseMs;
        this.batchSize = batchSize;
    }

    static Duration delayAfter(int attemptsSoFar) {
        return STEPS.get(Math.min(Math.max(attemptsSoFar, 0), STEPS.size() - 1));
    }

    public int runOnce() {
        if (!engine.sync()) {
            return 0;
        }
        int resolved = 0;
        for (Document d : letters.claimDue(DeadLetterStore.Stage.PROCESSING, clock.millis(), leaseMs, batchSize)) {
            String id = d.getString("_id");
            Document details = d.get("details", Document.class);
            String journeyKey = details == null ? null : details.getString("journeyKey");
            try {
                CanonicalEvent ev = CanonicalEventCodec.fromJson(d.getString("payload"));
                engine.uow().applyEvent(journeyKey, ev, clock.millis());
                letters.resolve(id, new Date(clock.millis()));
                metrics.retried("resolved", 1);
                resolved++;
            } catch (RuntimeException e) {
                if (Failures.isInfrastructure(e)) {
                    metrics.retried("deferred", 1);
                    LOG.warn("Retry of {} deferred (infrastructure): {}", id, e.toString());
                    continue; // the claim's lease runs out and the letter is tried again
                }
                int attempts = d.getInteger("attempts", 1);
                long now = clock.millis();
                letters.reschedule(id, new Date(now + delayAfter(attempts - 1).toMillis()), Failures.reason(e), new Date(now));
                metrics.retried("failed", 1);
            }
        }
        return resolved;
    }
}
