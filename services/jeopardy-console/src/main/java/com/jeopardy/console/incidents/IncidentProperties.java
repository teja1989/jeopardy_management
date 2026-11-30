package com.jeopardy.console.incidents;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Incident clustering (spec 005, FR-064). A cluster is {@code minImpactedEntities} or more orders that fell out on the
 * same step with the same error in the last {@code windowMinutes}, at {@code spikeMultiplier} times the hour before.
 */
@ConfigurationProperties(prefix = "jeopardy.incidents")
public record IncidentProperties(Boolean enabled, Long pollIntervalMs, Integer minImpactedEntities, Double spikeMultiplier,
                                 Integer windowMinutes, Integer resolveQuietMinutes, Boolean simulateEnabled) {

    public IncidentProperties {
        enabled = enabled == null || enabled;
        pollIntervalMs = pollIntervalMs == null ? 30_000L : pollIntervalMs;
        minImpactedEntities = minImpactedEntities == null ? 3 : Math.max(2, minImpactedEntities);
        spikeMultiplier = spikeMultiplier == null ? 2.0 : spikeMultiplier;
        windowMinutes = windowMinutes == null ? 10 : Math.max(5, windowMinutes);
        resolveQuietMinutes = resolveQuietMinutes == null ? 10 : Math.max(2, resolveQuietMinutes);
        simulateEnabled = simulateEnabled != null && simulateEnabled;
    }
}
