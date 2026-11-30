package com.jeopardy.engine.store.lanes;

import org.bson.Document;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * How one OMS topic is consumed (spec 003, FR-001). Stored in {@code topic_lanes} with {@code _id = laneId}; the event
 * processor re-reads it, so a topic is onboarded or tuned without a restart.
 *
 * @param consumers               consumer threads per instance; the processor caps it at the topic's partition count
 * @param maxFetchBytes           per-partition and per-fetch byte limit (large OMS payloads)
 * @param startFrom               where a brand-new consumer group starts: {@code latest} or {@code earliest}
 * @param archiveNoise            also archive records the adapter filters out as noise
 * @param correlationRetryMinutes how long unresolved events are retried before they are parked for a person
 * @param relevance               what happens to events no workflow needs (003/FR-019)
 */
public record LaneDefinition(String laneId, String topic, boolean enabled, Mode mode, int consumers,
                             int maxPollRecords, int maxFetchBytes, String startFrom, boolean archiveNoise,
                             int correlationRetryMinutes, Relevance relevance) {

    public enum Mode { LIVE, SHADOW }

    /**
     * 003/FR-019, what happens to signal events no workflow needs (a task no milestone tracks): MEASURE counts them
     * and still sends them on (the default, to see the saving before trusting it); ENFORCE stops them at the
     * processor (archived, last-activity refreshed, never sent to the engine); OFF neither counts nor stops them.
     */
    public enum Relevance { MEASURE, ENFORCE, OFF }

    public static final int DEFAULT_CONSUMERS = 4;
    public static final int DEFAULT_MAX_POLL_RECORDS = 200;
    public static final int DEFAULT_MAX_FETCH_BYTES = 16 * 1024 * 1024;
    public static final int DEFAULT_CORRELATION_RETRY_MINUTES = 30;

    private static final Pattern LANE_ID = Pattern.compile("[a-z0-9-]{3,40}");
    private static final Pattern TOPIC = Pattern.compile("[a-zA-Z0-9._-]{1,249}");

    /** Every reason this definition is invalid; empty when valid. */
    public List<String> problems() {
        List<String> p = new ArrayList<>();
        if (laneId == null || !LANE_ID.matcher(laneId).matches()) {
            p.add("laneId must match [a-z0-9-]{3,40}");
        }
        if (topic == null || !TOPIC.matcher(topic).matches()) {
            p.add("topic must be a valid Kafka topic name");
        }
        if (mode == null) {
            p.add("mode must be LIVE or SHADOW");
        }
        if (consumers < 1 || consumers > 64) {
            p.add("consumers must be 1-64");
        }
        if (maxPollRecords < 1 || maxPollRecords > 5000) {
            p.add("maxPollRecords must be 1-5000");
        }
        if (maxFetchBytes < 1024 * 1024 || maxFetchBytes > 64 * 1024 * 1024) {
            p.add("maxFetchBytes must be 1 MB-64 MB");
        }
        if (!"latest".equals(startFrom) && !"earliest".equals(startFrom)) {
            p.add("startFrom must be latest or earliest");
        }
        if (correlationRetryMinutes < 1 || correlationRetryMinutes > 1440) {
            p.add("correlationRetryMinutes must be 1-1440");
        }
        if (relevance == null) {
            p.add("relevance must be MEASURE, ENFORCE or OFF");
        }
        return p;
    }

    /**
     * Reads a lane from a file entry or document, applying defaults for missing optional fields. Unknown values are
     * kept as-is so {@link #problems()} can report them.
     */
    public static LaneDefinition fromMap(Map<String, ?> m) {
        Object id = m.containsKey("laneId") ? m.get("laneId") : m.get("_id");
        return new LaneDefinition(
                str(id),
                str(m.get("topic")),
                bool(m.get("enabled"), true),
                mode(m.get("mode")),
                integer(m.get("consumers"), DEFAULT_CONSUMERS),
                integer(m.get("maxPollRecords"), DEFAULT_MAX_POLL_RECORDS),
                integer(m.get("maxFetchBytes"), DEFAULT_MAX_FETCH_BYTES),
                m.get("startFrom") == null ? "latest" : str(m.get("startFrom")),
                bool(m.get("archiveNoise"), false),
                integer(m.get("correlationRetryMinutes"), DEFAULT_CORRELATION_RETRY_MINUTES),
                relevance(m.get("relevance")));
    }

    private static Relevance relevance(Object o) {
        if (o == null || o.toString().isBlank()) {
            return Relevance.MEASURE;
        }
        try {
            return Relevance.valueOf(o.toString().trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null; // reported by problems()
        }
    }

    /** The stored fields (without revision and audit fields). */
    public Document toDocument() {
        return new Document("_id", laneId)
                .append("topic", topic)
                .append("enabled", enabled)
                .append("mode", mode == null ? null : mode.name())
                .append("consumers", consumers)
                .append("maxPollRecords", maxPollRecords)
                .append("maxFetchBytes", maxFetchBytes)
                .append("startFrom", startFrom)
                .append("archiveNoise", archiveNoise)
                .append("correlationRetryMinutes", correlationRetryMinutes)
                .append("relevance", relevance == null ? null : relevance.name());
    }

    public LaneDefinition withEnabled(boolean value) {
        return new LaneDefinition(laneId, topic, value, mode, consumers, maxPollRecords, maxFetchBytes, startFrom,
                archiveNoise, correlationRetryMinutes, relevance);
    }

    private static String str(Object o) {
        return o == null ? null : o.toString().trim();
    }

    private static boolean bool(Object o, boolean dflt) {
        return o == null ? dflt : (o instanceof Boolean b ? b : Boolean.parseBoolean(o.toString()));
    }

    private static int integer(Object o, int dflt) {
        if (o == null) {
            return dflt;
        }
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(o.toString().trim());
        } catch (NumberFormatException e) {
            return Integer.MIN_VALUE; // reported by problems()
        }
    }

    private static Mode mode(Object o) {
        if (o == null) {
            return Mode.LIVE;
        }
        try {
            return Mode.valueOf(o.toString().trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null; // reported by problems()
        }
    }
}
