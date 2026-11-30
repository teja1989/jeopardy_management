package com.jeopardy.processor.archive;

import com.jeopardy.engine.core.adapter.EventAdapter;
import com.jeopardy.engine.core.model.RawAuditRecord;
import com.jeopardy.processor.pipeline.RecordIn;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * One row of ClickHouse {@code raw_events} (spec 003, FR-021): the redacted payload with its source position. The
 * payload is always the adapter's redacted copy; a record that could not be parsed is stored without payload.
 */
public record RawRow(String laneId, String topic, int partition, long offset, long ingestTimeMs, long eventTimeMs,
                     String eventId, String sourceDomain, String entityKey, String orderId, String customerId,
                     String processInstanceId, String parentProcessInstanceId, String eventType, boolean noise,
                     String errorCode, String payloadJson) {

    public static final String PARSE_ERROR = "PARSE_ERROR";

    public static RawRow of(String laneId, RecordIn r, RawAuditRecord a) {
        long eventTime = a.getEventTimeMs() > 0 ? a.getEventTimeMs() : r.timestampMs();
        return new RawRow(laneId, r.topic(), r.partition(), r.offset(), r.timestampMs(), eventTime,
                a.getEventId() == null || a.getEventId().isBlank() ? positionId(r) : a.getEventId(),
                a.getSourceDomain(), a.getEntityKey(), a.getOrderId(), a.getCustomerId(), a.getProcessInstanceId(),
                a.getParentProcessInstanceId(), a.getEventType(), a.isNoise(), a.getErrorCode(),
                a.getRedactedPayloadJson());
    }

    /**
     * The row a record gets, by the same rule on the live path and in catch-up (FR-021): parse errors without
     * payload, noise only when the lane archives noise, everything else with the redacted payload.
     */
    public static Optional<RawRow> forOutcome(String laneId, boolean archiveNoise, RecordIn r, EventAdapter.Outcome out) {
        if (out.isParseError()) {
            return Optional.of(parseError(laneId, r));
        }
        RawAuditRecord a = out.rawAudit();
        if (a == null || (a.isNoise() && !archiveNoise)) {
            return Optional.empty();
        }
        return Optional.of(of(laneId, r, a));
    }

    /** An unparseable record: position and timestamps only, never its content (it could not be redacted). */
    public static RawRow parseError(String laneId, RecordIn r) {
        return new RawRow(laneId, r.topic(), r.partition(), r.offset(), r.timestampMs(), r.timestampMs(),
                positionId(r), null, null, null, null, null, null, null, false, PARSE_ERROR, "");
    }

    private static String positionId(RecordIn r) {
        return r.topic() + ":" + r.partition() + ":" + r.offset();
    }

    /** Column values for a {@code JSONEachRow} insert. */
    public Map<String, Object> columns() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("event_id", nz(eventId));
        m.put("event_time", ClickHouseRawEvents.dateTime64(eventTimeMs));
        m.put("ingest_time", ClickHouseRawEvents.dateTime64(ingestTimeMs));
        m.put("source_topic", nz(topic));
        m.put("source_domain", nz(sourceDomain));
        m.put("entity_key", nz(entityKey));
        m.put("order_id", nz(orderId));
        m.put("customer_id", nz(customerId));
        m.put("process_instance_id", nz(processInstanceId));
        m.put("parent_process_instance_id", nz(parentProcessInstanceId));
        m.put("event_type", nz(eventType));
        m.put("is_noise", noise ? 1 : 0);
        m.put("error_code", nz(errorCode));
        m.put("payload_json", nz(payloadJson));
        m.put("lane_id", nz(laneId));
        m.put("source_partition", partition);
        m.put("source_offset", offset);
        return m;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
