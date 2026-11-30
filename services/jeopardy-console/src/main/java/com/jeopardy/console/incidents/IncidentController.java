package com.jeopardy.console.incidents;

import com.jeopardy.console.auth.CurrentUser;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Incidents (spec 005, FR-064): everyone signed in can see them; WRITE acknowledges and resolves; ADMIN runs a scan. */
@RestController
@RequestMapping("/api/v1/incidents")
public class IncidentController {

    public record SimulateIncidentRequest(String templateId, String errorCode, String orderType, Integer impactedCount,
                                          List<String> sampleEntityKeys) {
    }

    private final IncidentService incidents;

    public IncidentController(IncidentService incidents) {
        this.incidents = incidents;
    }

    @GetMapping
    public List<IncidentDto> list(@RequestParam(defaultValue = "true") boolean activeOnly,
                                  @RequestParam(defaultValue = "20") int limit) {
        return incidents.list(activeOnly, limit);
    }

    @PostMapping("/{incidentId}/acknowledge")
    @PreAuthorize("hasRole('WRITE')")
    public IncidentDto acknowledge(@PathVariable String incidentId) {
        return incidents.acknowledge(incidentId, CurrentUser.name());
    }

    @PostMapping("/{incidentId}/resolve")
    @PreAuthorize("hasRole('WRITE')")
    public IncidentDto resolve(@PathVariable String incidentId) {
        return incidents.resolve(incidentId, CurrentUser.name());
    }

    @PostMapping("/evaluate")
    @PreAuthorize("hasRole('ADMIN')")
    public IncidentService.ClusterScanSummary evaluate() {
        return incidents.evaluateNow();
    }

    @PostMapping("/simulate")
    @PreAuthorize("hasRole('ADMIN')")
    public IncidentDto simulate(@RequestBody(required = false) SimulateIncidentRequest req) {
        return incidents.simulate(req == null ? null : req.templateId(), req == null ? null : req.errorCode(),
                req == null ? null : req.orderType(), req != null && req.impactedCount() != null ? req.impactedCount() : 12,
                req == null ? null : req.sampleEntityKeys());
    }
}
