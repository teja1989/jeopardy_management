package com.jeopardy.processor.pipeline;

import java.util.List;

/** Publishes canonical events to {@code jeopardy.journey-events.v1}. */
public interface CanonicalPublisher {

    /**
     * Sends every event and returns only when all are acknowledged. Throws if any send fails, so the caller does not
     * commit the source offsets (spec 003, FR-016).
     */
    void publishAll(List<OutgoingEvent> events);
}
