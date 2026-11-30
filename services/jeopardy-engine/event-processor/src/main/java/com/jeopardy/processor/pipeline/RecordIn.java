package com.jeopardy.processor.pipeline;

/** One consumed source record, independent of the Kafka client types so the pipeline is testable without Kafka. */
public record RecordIn(String topic, int partition, long offset, long timestampMs, String value) {
}
