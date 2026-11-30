package com.jeopardy.processor.ops;

import com.jeopardy.processor.pipeline.Resolution;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.util.function.ToDoubleFunction;

/**
 * Per-lane metrics (spec 003, FR-030). Names start with {@code jeopardy.}; every series is tagged {@code lane}.
 * Consumer lag comes from the Kafka client's own metrics, bound per consumer by the lane worker.
 */
public final class ProcessorMetrics {

    private final MeterRegistry registry;

    public ProcessorMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public static ProcessorMetrics noop() {
        return new ProcessorMetrics(new SimpleMeterRegistry());
    }

    public MeterRegistry registry() {
        return registry;
    }

    public void records(String lane, long n) {
        registry.counter("jeopardy.lane.records", "lane", lane).increment(n);
    }

    public void noise(String lane, long n) {
        registry.counter("jeopardy.lane.noise", "lane", lane).increment(n);
    }

    /** 003/FR-019: signal events by why the engine needs them (NONE: a task no workflow tracks). */
    public void relevance(String lane, String reason, long n) {
        registry.counter("jeopardy.lane.relevance", "lane", lane, "reason", reason).increment(n);
    }

    /** 003/FR-019: untracked events stopped here (ENFORCE lanes). */
    public void untrackedDropped(String lane, long n) {
        registry.counter("jeopardy.lane.untracked.dropped", "lane", lane).increment(n);
    }

    public void published(String lane, long n) {
        registry.counter("jeopardy.lane.events.published", "lane", lane).increment(n);
    }

    public void resolution(String lane, Resolution r, long n) {
        registry.counter("jeopardy.lane.resolution", "lane", lane, "method", r.name()).increment(n);
    }

    public void deadLetters(String lane, String stage, long n) {
        registry.counter("jeopardy.lane.dead_letters", "lane", lane, "stage", stage).increment(n);
    }

    public Timer batchTimer(String lane) {
        return registry.timer("jeopardy.lane.batch", "lane", lane);
    }

    public void batchFailed(String lane) {
        registry.counter("jeopardy.lane.batch.failures", "lane", lane).increment();
    }

    public void archiveWritten(String lane, long rows) {
        registry.counter("jeopardy.archive.rows.written", "lane", lane).increment(rows);
    }

    public void archiveDropped(String lane, long rows) {
        registry.counter("jeopardy.archive.rows.dropped", "lane", lane).increment(rows);
    }

    public void catchUpRows(String topic, long rows) {
        registry.counter("jeopardy.archive.catchup.rows", "topic", topic).increment(rows);
    }

    public void correlationRetried(String outcome, long n) {
        registry.counter("jeopardy.correlation.retries", "outcome", outcome).increment(n);
    }

    public <T> void gauge(String name, T obj, ToDoubleFunction<T> fn) {
        registry.gauge(name, obj, fn);
    }
}
