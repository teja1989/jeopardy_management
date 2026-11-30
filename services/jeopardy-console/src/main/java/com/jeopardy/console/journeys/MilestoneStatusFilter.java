package com.jeopardy.console.journeys;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Canonical filter for milestone status predicates in {@code GET /api/v1/tracker/queue}.
 *
 * <p>Each enum constant owns a compile-time constant SQL fragment so user input is
 * never concatenated into SQL statements.
 */
public enum MilestoneStatusFilter {
    ANY(""),
    ACTIVE("status IN ('IN_PROGRESS', 'WARNING', 'JEOPARDY', 'IN_FALLOUT', 'BREACHED', 'PAUSED')"),
    ATTENTION("status IN ('WARNING', 'JEOPARDY', 'IN_FALLOUT', 'BREACHED')"),
    IN_PROGRESS("status = 'IN_PROGRESS'"),
    WARNING("status = 'WARNING'"),
    JEOPARDY("status = 'JEOPARDY'"),
    IN_FALLOUT("status = 'IN_FALLOUT'"),
    BREACHED("status = 'BREACHED'"),
    PAUSED("status = 'PAUSED'"),
    COMPLETED("status = 'COMPLETED'"),
    PENDING("status = 'PENDING'"),
    SKIPPED("status = 'SKIPPED'"),
    CANCELLED("status = 'CANCELLED'");

    private static final Pattern SAFE_ALIAS_PATTERN = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]{0,15}$");

    private final String statusClause;

    MilestoneStatusFilter(String statusClause) {
        this.statusClause = statusClause;
    }

    /**
     * Parses a user-supplied milestone status filter. Blank or {@code null} defaults to {@link #ANY};
     * unknown values are rejected with {@link IllegalArgumentException}.
     */
    public static MilestoneStatusFilter parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return ANY;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        try {
            return MilestoneStatusFilter.valueOf(normalized);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(
                    "Invalid milestoneStatus '" + raw
                            + "': expected ANY, ACTIVE, ATTENTION, IN_PROGRESS, WARNING, JEOPARDY, "
                            + "IN_FALLOUT, BREACHED, PAUSED, COMPLETED, PENDING, SKIPPED, or CANCELLED");
        }
    }

    /** Returns {@code true} when no milestone status restriction applies ({@link #ANY}). */
    public boolean isUnfiltered() {
        return this == ANY;
    }

    /**
     * Returns a compile-time constant SQL predicate scoped to {@code alias} (or empty string for {@link #ANY}).
     */
    public String sqlPredicate(String alias) {
        if (statusClause.isEmpty()) {
            return "";
        }
        if (alias == null || alias.isBlank()) {
            return statusClause;
        }
        String cleanAlias = alias.trim();
        if (!SAFE_ALIAS_PATTERN.matcher(cleanAlias).matches()) {
            throw new IllegalArgumentException("Invalid SQL table alias: '" + alias + "'");
        }
        return cleanAlias + "." + statusClause;
    }
}
