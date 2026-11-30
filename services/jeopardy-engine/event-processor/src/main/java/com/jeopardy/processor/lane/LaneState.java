package com.jeopardy.processor.lane;

/** A lane's state on this instance (spec 003, FR-031). */
public enum LaneState {
    /** Consuming normally. */
    RUNNING,
    /** The last batch failed; the same records are retried after a pause. Nothing was committed or skipped. */
    BACKING_OFF,
    /** Can't run: missing topic or adapter. Re-checked on every refresh. */
    ERROR,
    /** Disabled, or not started yet. */
    STOPPED
}
