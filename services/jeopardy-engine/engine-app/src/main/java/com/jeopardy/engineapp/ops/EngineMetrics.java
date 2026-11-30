package com.jeopardy.engineapp.ops;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import java.util.function.ToDoubleFunction;

/** Engine metrics (spec 004, FR-040). Names start with {@code jeopardy.engine.}. */
public final class EngineMetrics {

    private final MeterRegistry registry;

    public EngineMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public static EngineMetrics noop() {
        return new EngineMetrics(new SimpleMeterRegistry());
    }

    public MeterRegistry registry() {
        return registry;
    }

    public void events(String outcome, long n) {
        registry.counter("jeopardy.engine.events", "outcome", outcome).increment(n);
    }

    public Timer batchTimer() {
        return registry.timer("jeopardy.engine.batch");
    }

    public void batchFailed() {
        registry.counter("jeopardy.engine.batch.failures").increment();
    }

    public void timers(String outcome, long n) {
        registry.counter("jeopardy.engine.timers", "outcome", outcome).increment(n);
    }

    public void relayed(String kind, long n) {
        registry.counter("jeopardy.engine.relay.sent", "kind", kind).increment(n);
    }

    public void retried(String outcome, long n) {
        registry.counter("jeopardy.engine.retries", "outcome", outcome).increment(n);
    }

    public <T> void gauge(String name, T obj, ToDoubleFunction<T> fn) {
        registry.gauge(name, obj, fn);
    }

    public <T> void gauge(String name, String tagKey, String tagValue, T obj, ToDoubleFunction<T> fn) {
        io.micrometer.core.instrument.Gauge.builder(name, obj, fn).tag(tagKey, tagValue).register(registry);
    }
}
