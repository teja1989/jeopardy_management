package com.jeopardy.processor.pipeline;

/** How an event's journey was found (spec 003, FR-013); counted per lane. */
public enum Resolution {
    /** The payload carried the entity (business key). */
    BUSINESS_KEY,
    /** Found through the process registry (own process or an ancestor). */
    PROCESS_LOOKUP,
    /** Not found yet: parked and retried (LIVE) or counted (SHADOW). */
    UNRESOLVED
}
