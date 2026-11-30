package com.jeopardy.console.analytics;

import com.jeopardy.console.journeys.JourneyScope;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.format.DateTimeParseException;

/** The Overview tiles (spec 005, FR-079). Read-only: anyone signed in. */
@RestController
public class OverviewController {

    private final OverviewKpiService kpis;

    public OverviewController(OverviewKpiService kpis) {
        this.kpis = kpis;
    }

    @GetMapping("/api/v1/overview/kpis")
    public OverviewKpiService.Kpis kpis(@RequestParam(required = false) String from,
                                        @RequestParam(required = false) String to,
                                        @RequestParam(required = false) String orderFamily,
                                        @RequestParam(required = false) String orderType,
                                        @RequestParam(required = false) String itemType,
                                        @RequestParam(required = false) String accountType,
                                        @RequestParam(required = false) String channel,
                                        @RequestParam(required = false) String region,
                                        @RequestParam(defaultValue = "CUSTOMER") String journeyRole) {
        return kpis.kpis(instant(from), instant(to), blankToNull(orderFamily), blankToNull(orderType), blankToNull(itemType),
                blankToNull(accountType), blankToNull(channel), blankToNull(region), JourneyScope.parse(journeyRole, JourneyScope.CUSTOMER));
    }

    private static Instant instant(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("'" + raw + "' is not an ISO-8601 instant");
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() || "ALL".equalsIgnoreCase(s.trim()) ? null : s.trim();
    }
}
