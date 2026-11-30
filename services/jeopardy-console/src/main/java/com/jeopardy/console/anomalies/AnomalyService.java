package com.jeopardy.console.anomalies;

import com.jeopardy.console.alerts.AlertRoutingService;
import com.jeopardy.console.common.ConsoleLeases;
import com.jeopardy.console.stream.SseHub;
import com.jeopardy.console.stream.UiDeltaEvent;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Runs every enabled anomaly rule on one console instance at a time (spec 005, FR-073) and pages Teams once when a
 * rule reaches HIGH (FR-074). A rule that throws is reported in the log and skipped; the others still run.
 */
@Service
public class AnomalyService {

    private static final Logger log = LoggerFactory.getLogger(AnomalyService.class);
    private static final String LEASE = "anomaly-scan";

    public record ScanSummary(int rules, int firing, int opened, int resolved, int paged, List<String> errors) {
    }

    private final AnomalyRuleStore rules;
    private final AnomalyDetectors detectors;
    private final AnomalyStore store;
    private final AlertRoutingService alerts;
    private final SseHub sse;
    private final ConsoleLeases leases;
    private final boolean enabled;
    private final long intervalMs;
    private final String instanceId = UUID.randomUUID().toString();

    public AnomalyService(AnomalyRuleStore rules, AnomalyDetectors detectors, AnomalyStore store, AlertRoutingService alerts,
                          SseHub sse, ConsoleLeases leases,
                          @Value("${jeopardy.anomalies.enabled:true}") boolean enabled,
                          @Value("${jeopardy.anomalies.interval-ms:60000}") long intervalMs) {
        this.rules = rules;
        this.detectors = detectors;
        this.store = store;
        this.alerts = alerts;
        this.sse = sse;
        this.leases = leases;
        this.enabled = enabled;
        this.intervalMs = intervalMs;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void seed() {
        rules.seedDefaults();
    }

    @Scheduled(fixedDelayString = "${jeopardy.anomalies.interval-ms:60000}", initialDelay = 20_000)
    public void scheduledScan() {
        if (!enabled) {
            return;
        }
        try {
            if (leases.tryLease(LEASE, instanceId, Duration.ofMillis(intervalMs * 3), Instant.now())) {
                scan(Instant.now());
            }
        } catch (RuntimeException e) {
            log.warn("Anomaly scan failed: {}", e.getMessage());
        }
    }

    public ScanSummary scan(Instant now) {
        int firing = 0, opened = 0, resolved = 0, paged = 0;
        List<String> errors = new ArrayList<>();
        List<AnomalyRule> all = rules.all();
        for (AnomalyRule rule : all) {
            if (!rule.enabled()) {
                if (store.resolve(rule.ruleId(), now)) {
                    resolved++;
                }
                continue;
            }
            AnomalyDetectors.Finding f;
            try {
                f = detectors.evaluate(rule, now);
            } catch (RuntimeException e) {
                errors.add(rule.ruleId() + ": " + e.getMessage());
                log.warn("Anomaly rule {} failed: {}", rule.ruleId(), e.getMessage());
                continue;
            }
            if (f.severity() == null) {
                if (store.resolve(rule.ruleId(), now)) {
                    resolved++;
                    publish(rule.ruleId(), "ANOMALY_RESOLVED", "RESOLVED", null, f.detail());
                }
                continue;
            }
            firing++;
            Document a = store.upsert(f, now);
            if (Boolean.TRUE.equals(a.remove("_new"))) {
                opened++;
            }
            if ("HIGH".equals(f.severity()) && a.getDate("pagedAt") == null) {
                alerts.dispatchAnomalyAlert(a);
                store.markPaged(a.getString("_id"), now);
                paged++;
            }
            publish(a.getString("_id"), "ANOMALY_UPDATED", a.getString("status"), f.severity(), f.detail());
        }
        return new ScanSummary(all.size(), firing, opened, resolved, paged, errors);
    }

    private void publish(String id, String type, String status, String severity, String detail) {
        sse.publishDelta(new UiDeltaEvent(type, id, null, null, null, null, null, null, detail, status, severity,
                false, true, Instant.now(), Map.of("anomalyId", id)));
    }
}
