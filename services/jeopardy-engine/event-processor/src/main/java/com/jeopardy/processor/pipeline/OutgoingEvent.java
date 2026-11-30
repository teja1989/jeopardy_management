package com.jeopardy.processor.pipeline;

/** A canonical event ready to publish: key = journey key, value = compact JSON, plus where it came from. */
public record OutgoingEvent(String journeyKey, String eventId, String json, String laneId, String sourceTopic,
                            int sourcePartition, long sourceOffset) {
}
