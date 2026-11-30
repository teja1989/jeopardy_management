package com.jeopardy.console.incidents;

import com.jeopardy.console.alerts.AlertRoutingService;
import com.jeopardy.console.common.ResourceNotFoundException;
import com.jeopardy.console.stream.SseHub;
import com.jeopardy.console.stream.UiDeltaEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Incident clustering (spec 005, FR-064): many orders failing the same way become one incident with one Teams card,
 * and per-order alerts for that pattern are suppressed while it is active. Ported from jeopardy-api; reads MongoDB.
 */
@Service
public class IncidentService {

    private static final Logger log = LoggerFactory.getLogger(IncidentService.class);
    private static final String LEASE = "incident-scan";

    public record ClusterScanSummary(int detectedClusters, int newlyOpened, int updatedExisting, int autoResolved,
                                     List<IncidentDto> activeIncidents) {
    }

    private final IncidentProperties props;
    private final IncidentStore store;
    private final AlertRoutingService alerts;
    private final SseHub sse;
    private final com.jeopardy.console.common.ConsoleLeases leases;
    private final String instanceId = UUID.randomUUID().toString();

    public IncidentService(IncidentProperties props, IncidentStore store, AlertRoutingService alerts, SseHub sse,
                           com.jeopardy.console.common.ConsoleLeases leases) {
        this.leases = leases;
        this.props = props;
        this.store = store;
        this.alerts = alerts;
        this.sse = sse;
    }

    @Scheduled(fixedDelayString = "${jeopardy.incidents.poll-interval-ms:30000}", initialDelay = 15_000)
    public void scheduledEvaluate() {
        if (!props.enabled()) {
            return;
        }
        try {
            if (leases.tryLease(LEASE, instanceId, Duration.ofMillis(props.pollIntervalMs() * 3), Instant.now())) {
                evaluate(Instant.now());
            }
        } catch (RuntimeException e) {
            log.warn("Incident scan failed: {}", e.getMessage());
        }
    }

    public ClusterScanSummary evaluateNow() {
        return evaluate(Instant.now());
    }

    ClusterScanSummary evaluate(Instant now) {
        List<IncidentStore.SpikeCandidate> candidates = store.detectSpikes(props.minImpactedEntities(), props.spikeMultiplier(),
                Duration.ofMinutes(props.windowMinutes()), now);
        int opened = 0;
        int updated = 0;
        for (IncidentStore.SpikeCandidate c : candidates) {
            String fp = fingerprint("FALLOUT", c.templateId(), c.errorCode(), c.orderType());
            String severity = c.currentCount() >= props.minImpactedEntities() * 3 || c.spikeMultiplier() >= 5.0 ? "CRITICAL" : "HIGH";
            String title = title(c.templateId(), c.errorCode(), c.currentCount(), c.orderType());
            Optional<IncidentDto> existing = store.findActiveByFingerprint(fp);
            if (existing.isEmpty()) {
                IncidentDto fresh = new IncidentDto(newId(), fp, "FALLOUT", c.templateId(), c.errorCode(), c.orderType(), "OPEN",
                        severity, title, c.currentCount(), c.baselineAvg(), c.spikeMultiplier(), c.currentCount(),
                        c.sampleEntityKeys(), null, null, now, now, null, now);
                if (store.insertActive(fresh).isPresent()) {
                    opened++;
                    alerts.dispatchIncidentAlert(fresh);
                    publish(fresh, "INCIDENT_OPENED");
                }
                continue;
            }
            IncidentDto cur = existing.get();
            // Severity never drops while the incident is active; an escalation sends a new card.
            String nextSeverity = "CRITICAL".equals(cur.severity()) ? "CRITICAL" : severity;
            boolean escalated = !nextSeverity.equals(cur.severity());
            IncidentDto next = new IncidentDto(cur.incidentId(), fp, cur.domain(), c.templateId(), c.errorCode(), c.orderType(),
                    cur.status(), nextSeverity, title, c.currentCount(), c.baselineAvg(), c.spikeMultiplier(),
                    Math.max(cur.impactedEntityCount(), c.currentCount()),
                    c.sampleEntityKeys().isEmpty() ? cur.sampleEntityKeys() : c.sampleEntityKeys(), cur.acknowledgedBy(),
                    cur.acknowledgedAt(), cur.openedAt(), now, null, now);
            IncidentDto saved = store.save(next);
            updated++;
            if (escalated) {
                alerts.dispatchIncidentAlert(saved);
            }
            publish(saved, "INCIDENT_UPDATED");
        }
        List<IncidentDto> resolved = store.resolveQuiet(Duration.ofMinutes(props.resolveQuietMinutes()), now);
        resolved.forEach(r -> publish(r, "INCIDENT_RESOLVED"));
        return new ClusterScanSummary(candidates.size(), opened, updated, resolved.size(), store.list(true, 25));
    }

    public List<IncidentDto> list(boolean activeOnly, int limit) {
        return store.list(activeOnly, limit);
    }

    public IncidentDto acknowledge(String incidentId, String actor) {
        IncidentDto cur = active(incidentId);
        Instant now = Instant.now();
        IncidentDto saved = store.save(IncidentStore.withStatus(cur, "ACKNOWLEDGED", actor, now, null, now));
        publish(saved, "INCIDENT_ACKNOWLEDGED");
        return saved;
    }

    public IncidentDto resolve(String incidentId, String actor) {
        IncidentDto cur = active(incidentId);
        Instant now = Instant.now();
        IncidentDto saved = store.save(IncidentStore.withStatus(cur, "RESOLVED",
                cur.acknowledgedBy() != null ? cur.acknowledgedBy() : actor,
                cur.acknowledgedAt() != null ? cur.acknowledgedAt() : now, now, now));
        publish(saved, "INCIDENT_RESOLVED");
        return saved;
    }

    /**
     * A synthetic incident to check banners, cards and suppression end to end. Off unless
     * {@code jeopardy.incidents.simulate-enabled} (on in the local profile only): it pages Teams and suppresses alerts.
     */
    public IncidentDto simulate(String templateId, String errorCode, String orderType, int impactedCount, List<String> samples) {
        if (!props.simulateEnabled()) {
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN,
                    "Simulated incidents are disabled in this environment");
        }
        Instant now = Instant.now();
        String tmpl = blank(templateId) ? "TMPL_PORT_IN" : templateId.trim();
        String err = blank(errorCode) ? "ERR_DONOR_TIMEOUT" : errorCode.trim();
        String ot = blank(orderType) ? "SALES" : orderType.trim();
        int count = Math.max(Math.min(impactedCount, 10_000), props.minImpactedEntities());
        String fp = fingerprint("SIMULATED", tmpl, err, ot);
        IncidentDto inc = new IncidentDto(store.findActiveByFingerprint(fp).map(IncidentDto::incidentId).orElseGet(IncidentService::newId),
                fp, "SIMULATED", tmpl, err, ot, "OPEN", count >= 10 ? "CRITICAL" : "HIGH", "[Simulated] " + title(tmpl, err, count, ot),
                count, 1.5, Math.round(count / 1.5 * 10.0) / 10.0, count,
                samples == null ? new ArrayList<>() : samples.stream().limit(5).toList(), null, null, now, now, null, now);
        IncidentDto saved = store.findActiveByFingerprint(fp).isPresent() ? store.save(inc) : store.insertActive(inc).orElse(inc);
        alerts.dispatchIncidentAlert(saved);
        publish(saved, "INCIDENT_OPENED");
        return saved;
    }

    private IncidentDto active(String id) {
        IncidentDto cur = store.findById(id).orElseThrow(() -> new ResourceNotFoundException("Incident not found: " + id));
        if (!cur.isActive()) {
            throw new IllegalArgumentException("Incident " + id + " is already resolved");
        }
        return cur;
    }

    private void publish(IncidentDto inc, String type) {
        sse.publishDelta(new UiDeltaEvent(type, inc.incidentId(), null, null, null, inc.orderType(), null, inc.templateId(),
                inc.title(), inc.status(), inc.severity(), true, true, Instant.now(),
                Map.of("incidentId", inc.incidentId(), "errorCode", String.valueOf(inc.errorCode()),
                        "impactedEntityCount", inc.impactedEntityCount(), "spikeMultiplier", inc.spikeMultiplier())));
    }

    static String fingerprint(String domain, String templateId, String errorCode, String orderType) {
        return (domain + "|" + templateId + "|" + errorCode + "|" + orderType).toUpperCase();
    }

    private static String newId() {
        return "INC-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String title(String templateId, String errorCode, int count, String orderType) {
        String step = templateId == null ? "Milestone" : templateId.replaceFirst("^TMPL_", "").replace('_', ' ').toLowerCase();
        step = step.isEmpty() ? "Milestone" : Character.toUpperCase(step.charAt(0)) + step.substring(1);
        return step + " — " + errorCode + " spike (" + count + " " + orderType + " orders impacted)";
    }
}
