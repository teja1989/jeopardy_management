package com.jeopardy.console.common;

import org.springframework.stereotype.Component;

import java.util.List;

/**
 * What this console build serves, reported by {@code /auth/me} so the UI shows "coming in the next release" for the
 * rest (spec 005, FR-041). Batch B (005b-1) added studio, analytics, incidents and assistant; 006a added replay.
 */
@Component
public class Features {

    public List<String> enabled() {
        return List.of("orders", "journeys", "fallouts", "routing", "live-updates", "teams-alerts", "users",
                "analytics", "studio", "incidents", "assistant", "replay");
    }
}
