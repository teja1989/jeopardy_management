package com.jeopardy.console.journeys;

import java.util.Locale;

/**
 * Which side of the customer-journey split an analytics query covers (ADR-013).
 *
 * <ul>
 *   <li>{@link #CUSTOMER}: orders the customer submitted and their line items. This is order volume and
 *       order SLA; the default for Overview KPIs.</li>
 *   <li>{@link #COMPANION}: orders the business created for a customer order (internal promos, trade-ins,
 *       change orders, installs): companion workload, measured on its own SLA.</li>
 *   <li>{@link #ALL}: both, i.e. total engine workload.</li>
 * </ul>
 */
public enum JourneyScope {
    CUSTOMER,
    COMPANION,
    ALL;

    /** Value for {@code journey_role} filters; {@code ALL} is treated as "no filter" by the query builder. */
    public String filterValue() {
        return name();
    }

    public static JourneyScope parse(String raw, JourneyScope fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return JourneyScope.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(
                    "Invalid journeyRole '" + raw + "': expected CUSTOMER, COMPANION or ALL");
        }
    }
}
