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

    /**
     * @param enabled       write ANALYTICS outbox rows (004/FR-030)
     * @param writerEnabled drain them into ClickHouse (005/FR-062); off when ClickHouse isn't reachable from here
     */
    public record Analytics(boolean enabled, boolean writerEnabled, String url, String username, String password,
                            String database, Duration interval, int batchSize, Duration lease) {
        /**
         * Rows only, no writer (tests and environments without ClickHouse). A factory, not a second constructor:
         * a record with two constructors is not bound from configuration by Spring.
         */
        public static Analytics rowsOnly(boolean enabled) {
            return new Analytics(enabled, false, null, null, null, "jeopardy", Duration.ofSeconds(2), 1000, Duration.ofSeconds(60));
        }
    }

    public record Actuator(String username, String password) {
    }
}
