package com.jeopardy.console.alerts;

import com.jeopardy.console.incidents.IncidentStore;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * Storm suppression (spec 005, FR-064): an order alert is not sent when an active incident already covers its failure
 * pattern; the incident's own card was sent instead.
 */
@Component
public class IncidentLookup {

    public record ActiveIncident(String incidentId) {
    }

    private final IncidentStore incidents;

    public IncidentLookup(IncidentStore incidents) {
        this.incidents = incidents;
    }

    public Optional<ActiveIncident> findActiveIncidentMatchingAlert(String templateId, String errorCode, String orderType) {
        return incidents.findActiveMatching(templateId, errorCode, orderType).map(i -> new ActiveIncident(i.incidentId()));
    }
}
