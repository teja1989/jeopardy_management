package com.jeopardy.processor.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Settings of {@code jeopardy-event-processor}. Lanes are not here: they live in MongoDB ({@code topic_lanes}) so a
 * topic is onboarded without a restart. Secrets (MongoDB URI, ClickHouse password, actuator password) come from Vault
 * or the environment, never from this file.
 */
@ConfigurationProperties("jeopardy.processor")
public record ProcessorProperties(
        String instanceId,
        Mongo mongo,
        Kafka kafka,
        Correlation correlation,
        Archive archive,
        Actuator actuator,
        Duration laneRefresh,
        Duration bundleRefresh,
        int maxCanonicalBytes) {

    public record Mongo(String uri, String database) {
    }

    /**
     * @param groupPrefix consumer group per lane: {@code <groupPrefix><laneId>}
     * @param ackTimeout  how long a batch waits for publish acknowledgements before it is retried
     */
    public record Kafka(String bootstrapServers, String journeyTopic, String groupPrefix, Duration ackTimeout) {
    }

    /**
     * @param interval   how often the retry worker looks for due letters
     * @param lease      how long a claimed letter is reserved for this instance
     * @param maxDepth   parent-process walk limit
     * @param cacheSize  process-to-journey cache entries
     * @param cacheTtl   process-to-journey cache expiry after last access
     */
    public record Correlation(Duration interval, Duration lease, int batchSize, int maxDepth, long cacheSize,
                              Duration cacheTtl) {
    }

    /**
     * @param enabled         false turns the whole archive path off (journeys are unaffected)
     * @param queueBatches    batches waiting for ClickHouse before new ones are dropped (and later caught up)
     * @param coolDown        after a failed write, drop batches for this long instead of waiting on ClickHouse
     * @param catchUpInterval how often the catch-up worker runs
     * @param quietPeriod     a partition with no archive progress for this long gets its trailing range queued
     */
    public record Archive(boolean enabled, String url, String username, String password, String database,
                          Duration timeout, int queueBatches, Duration coolDown, Duration catchUpInterval,
                          Duration quietPeriod, Duration gapLease, int chunkRows, int maxGapsPerRun) {
    }

    /** Credentials for every actuator endpoint except health and info. No password: those endpoints are closed. */
    public record Actuator(String username, String password) {
    }
}
