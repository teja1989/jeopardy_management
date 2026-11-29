package com.jeopardy.engine.core.adapter;

import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.DlqMessage;
import com.jeopardy.engine.core.model.RawAuditRecord;
import com.jeopardy.engine.core.model.RawKafkaMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * Config-driven 1-to-N event adapter: noise filter, PII redaction and parse-error isolation (spec 002, FR-004).
 *
 * <p>Pure and runtime-agnostic: the same logic Flink Stage 1 ran, with no framework types. The caller (the event
 * processor, spec 003) decides where each part of an {@link Outcome} goes: canonical events to the re-key topic, the
 * raw audit record to ClickHouse, a parse error to {@code dead_letters}.
 *
 * <p>Not thread-safe across {@link #updateBundle} calls; use one instance per consumer thread or synchronise reloads.
 */
public final class EventAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(EventAdapter.class);

    /** Result of adapting one source record. Exactly one of {@code parseError} or the other fields is meaningful. */
    public record Outcome(DlqMessage parseError, RawAuditRecord rawAudit, List<CanonicalEvent> events) {
        public boolean isParseError() {
            return parseError != null;
        }
    }

    private CompiledAdapterRegistry registry = CompiledAdapterRegistry.empty();
    private String bundleJson;

    public EventAdapter() {
    }

    /** Starts with a bundle; an invalid bundle leaves the adapter with an empty registry (logged). */
    public EventAdapter(String initialBundleJson) {
        if (initialBundleJson != null && !initialBundleJson.isBlank()) {
            if (!updateBundle(initialBundleJson)) {
                LOG.error("Initial config bundle is invalid; starting with an empty adapter registry");
            }
        }
    }

    /**
     * Hot-reloads the adapter bundle. An invalid bundle is rejected and the previous one stays active.
     *
     * @return true when the new bundle is active
     */
    public boolean updateBundle(String newBundleJson) {
        if (newBundleJson == null || newBundleJson.isBlank()) {
            LOG.warn("Ignoring blank config bundle");
            return false;
        }
        if (newBundleJson.equals(bundleJson)) {
            return true;
        }
        try {
            CompiledAdapterRegistry compiled = CompiledAdapterRegistry.fromBundleJson(newBundleJson);
            this.registry = compiled;
            this.bundleJson = newBundleJson;
            LOG.info("Adapter bundle v{} active ({} adapters across topics {})",
                    compiled.getBundleVersion(), compiled.getAdapterCount(), compiled.getRegisteredTopics());
            return true;
        } catch (Exception ex) {
            LOG.error("Rejecting invalid config bundle; keeping v{}: {}", registry.getBundleVersion(), ex.getMessage());
            return false;
        }
    }

    public CompiledAdapterRegistry registry() {
        return registry;
    }

    /** Adapts one source record. Never throws for bad input: malformed payloads come back as a parse error. */
    public Outcome adapt(RawKafkaMessage msg) {
        AdapterEvaluationResult result = registry.evaluate(msg);
        if (result.hasParseError()) {
            return new Outcome(result.getParseError(), null, List.of());
        }
        String redactedJson = result.getRawAuditRecord() != null
                ? result.getRawAuditRecord().getRedactedPayloadJson()
                : null;
        for (CanonicalEvent event : result.getCanonicalEvents()) {
            if (redactedJson != null && event.getRawPayloadJson() == null) {
                event.setRawPayloadJson(redactedJson);
            }
        }
        return new Outcome(null, result.getRawAuditRecord(), List.copyOf(result.getCanonicalEvents()));
    }
}
