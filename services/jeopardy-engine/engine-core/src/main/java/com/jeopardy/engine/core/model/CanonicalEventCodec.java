package com.jeopardy.engine.core.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The wire format of {@code jeopardy.journey-events.v1} (spec 003, FR-015): a canonical event as compact JSON, without
 * the raw payload (that lives in ClickHouse {@code raw_events}) and without null fields. The event processor writes it;
 * the engine (spec 004) and replay (spec 006) read it, so both sides share this one codec.
 *
 * <p>Unknown fields are ignored on read, so a newer processor can add fields before the engine knows them.
 */
public final class CanonicalEventCodec {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private CanonicalEventCodec() {
    }

    /** Compact JSON; the event's raw payload is left out without modifying the event. */
    public static String toJson(CanonicalEvent event) {
        String raw = event.getRawPayloadJson();
        try {
            event.setRawPayloadJson(null);
            return MAPPER.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("canonical event is not serialisable: " + e.getOriginalMessage(), e);
        } finally {
            event.setRawPayloadJson(raw);
        }
    }

    public static CanonicalEvent fromJson(String json) {
        try {
            return MAPPER.readValue(json, CanonicalEvent.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("not a canonical event: " + e.getOriginalMessage(), e);
        }
    }
}
