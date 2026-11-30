package com.jeopardy.engineapp.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Settings of {@code jeopardy-engine} (spec 004, plan "Configuration"). Secrets (MongoDB URI, actuator password) come
 * from Vault or the environment, never from this file.
 */
@ConfigurationProperties("jeopardy.engine")
public record EngineProperties(
        String instanceId,
        Mongo mongo,
        Kafka kafka,
        int consumers,
        int maxPollRecords,
        Watermark watermark,
        Timers timers,
        Duration staleAlertThreshold,
        Relay relay,
        Retry retry,
        Routing routing,
        Analytics analytics,
        Actuator actuator,
        Duration bundleRefresh) {

    public record Mongo(String uri, String database) {
    }

    public record Kafka(String bootstrapServers, String groupId, String journeyTopic, String notificationsTopic,
                        Duration ackTimeout) {
    }

    /**
     * @param allowedLateness how far behind the slowest partition's event time timers fire
     * @param idleTimeout     a caught-up partition with no record for this long stops holding the watermark
     * @param heartbeat       how often each consumer reports its partitions when nothing arrives
     */
    public record Watermark(Duration allowedLateness, Duration idleTimeout, Duration heartbeat) {
    }

    public record Timers(Duration interval, Duration lease, int batchSize) {
    }

    public record Relay(Duration interval, Duration lease, int batchSize) {
    }

    /** PROCESSING dead letters: how often due letters are tried, and for how long before they are PARKED. */
    public record Retry(Duration interval, Duration lease, int batchSize, Duration window) {
    }

    public record Routing(String defaultTeam, Duration refresh) {
    }

    public record Analytics(boolean enabled) {
    }

    public record Actuator(String username, String password) {
    }
}
