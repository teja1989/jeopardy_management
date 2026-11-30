package com.jeopardy.console.alerts;

import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * Storm suppression: an order alert is not sent when an active incident already covers its failure pattern. Incidents
 * are ported in batch B (spec 005, FR-064); until then nothing is suppressed this way.
 */
@Component
public class IncidentLookup {

    public record ActiveIncident(String incidentId) {
    }

    public Optional<ActiveIncident> findActiveIncidentMatchingAlert(String templateId, String errorCode, String orderType) {
        return Optional.empty();
    }
}
