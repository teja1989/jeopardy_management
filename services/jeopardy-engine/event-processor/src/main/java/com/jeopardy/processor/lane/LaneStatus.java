package com.jeopardy.processor.lane;

/** What the lanes endpoint and health report for one lane on this instance. */
public record LaneStatus(String laneId, String topic, String mode, LaneState state, String detail, int threads,
                         long revision) {
}
