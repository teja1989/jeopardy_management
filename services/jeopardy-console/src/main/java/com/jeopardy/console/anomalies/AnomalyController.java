package com.jeopardy.console.anomalies;

import com.jeopardy.console.auth.CurrentUser;
import com.jeopardy.console.common.ResourceNotFoundException;
import org.bson.Document;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Attention and anomalies (spec 005, FR-072..FR-075). Everyone signed in sees them; WRITE acknowledges; ADMIN edits
 * rules and can run a scan now. The actor is always the signed-in user.
 */
@RestController
@RequestMapping("/api/v1")
public class AnomalyController {

    private final AnomalyStore store;
    private final AnomalyRuleStore rules;
    private final AnomalyService service;

    public AnomalyController(AnomalyStore store, AnomalyRuleStore rules, AnomalyService service) {
        this.store = store;
        this.rules = rules;
        this.service = service;
    }

    /** The users' Overview: problems with orders only (spec 005, FR-075, FR-078). */
    @GetMapping("/attention")
    public Map<String, Object> attention() {
        return summary(store.list(true, 100).stream().filter(d -> !AnomalyRule.isSystemKind(d.getString("kind"))).toList());
    }

    /** Admin System health: the pipeline and configuration checks (spec 005, FR-078). */
    @GetMapping("/system-health")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> systemHealth() {
        return summary(store.list(true, 100).stream().filter(d -> AnomalyRule.isSystemKind(d.getString("kind"))).toList());
    }

    private static Map<String, Object> summary(List<Document> open) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("generatedAt", Instant.now());
        out.put("high", open.stream().filter(d -> "HIGH".equals(d.getString("severity"))).count());
        out.put("warn", open.stream().filter(d -> "WARN".equals(d.getString("severity"))).count());
        out.put("anomalies", open.stream().map(AnomalyController::view).toList());
        return out;
    }

    /** Every anomaly, open or not, order or system: an admin tool (spec 005, FR-078). */
    @GetMapping("/anomalies")
    @PreAuthorize("hasRole('ADMIN')")
    public List<Map<String, Object>> list(@RequestParam(defaultValue = "false") boolean openOnly,
                                          @RequestParam(defaultValue = "50") int limit) {
        return store.list(openOnly, limit).stream().map(AnomalyController::view).toList();
    }

    @PostMapping("/anomalies/{id}/acknowledge")
    @PreAuthorize("hasRole('WRITE')")
    public Map<String, Object> acknowledge(@PathVariable String id) {
        Document a = store.get(id);
        if (a != null && AnomalyRule.isSystemKind(a.getString("kind")) && !CurrentUser.hasRole("ADMIN")) {
            // System health belongs to admins (FR-078)
            throw new org.springframework.security.access.AccessDeniedException("Only an admin acknowledges a system health item");
        }
        return store.acknowledge(id, CurrentUser.name(), Instant.now()).map(AnomalyController::view)
                .orElseThrow(() -> new ResourceNotFoundException("Anomaly not found: " + id));
    }

    @PostMapping("/anomalies/scan")
    @PreAuthorize("hasRole('ADMIN')")
    public AnomalyService.ScanSummary scan() {
        return service.scan(Instant.now());
    }

    @GetMapping("/admin/anomaly-rules")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> listRules() {
        return Map.of("rules", rules.all(), "kinds", AnomalyRule.KINDS, "filterFields", AnomalyRule.FILTER_KEYS);
    }

    /** Editable fields of a rule; anything else in the body is ignored. Enabled unless said otherwise. */
    public record RuleRequest(String kind, String name, Boolean enabled, Double warnAt, Double highAt,
                              Map<String, Object> params, Map<String, Object> filter) {
    }

    @PutMapping("/admin/anomaly-rules/{ruleId}")
    @PreAuthorize("hasRole('ADMIN')")
    public AnomalyRule saveRule(@PathVariable String ruleId, @RequestBody RuleRequest body) {
        return rules.save(new AnomalyRule(ruleId, body.kind(), body.name(), body.enabled() == null || body.enabled(),
                body.warnAt(), body.highAt(), body.params(), body.filter(), false, null, null), CurrentUser.name());
    }

    @DeleteMapping("/admin/anomaly-rules/{ruleId}")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> deleteRule(@PathVariable String ruleId) {
        rules.delete(ruleId, CurrentUser.name());
        return Map.of("ruleId", ruleId, "deleted", true);
    }

    static Map<String, Object> view(Document d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("anomalyId", d.getString("_id"));
        for (String k : List.of("ruleId", "kind", "name", "severity", "peakSeverity", "measure", "unit", "total", "detail",
                "status", "acknowledgedBy")) {
            m.put(k, d.get(k));
        }
        for (String k : List.of("openedAt", "lastSeenAt", "resolvedAt", "pagedAt", "acknowledgedAt")) {
            m.put(k, d.getDate(k) == null ? null : d.getDate(k).toInstant());
        }
        m.put("subjects", d.get("subjects"));
        return m;
    }
}
