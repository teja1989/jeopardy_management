package com.jeopardy.console.fallouts;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/** Validates work-queue filters and assembles the response (items, totals, facets, per-queue stats). */
@Service
public class FalloutWorkQueueService {

    /** Which fallouts to list. OPEN = OPEN, IN_QUEUE, RETRYING (the work still to do). */
    public enum StatusGroup { OPEN, RESOLVED, ALL }

    static final int MAX_LIMIT = 200;
    private static final Pattern SAFE_VALUE = Pattern.compile("^[A-Za-z0-9_.:\\-]{1,128}$");
    private static final Pattern SAFE_SEARCH = Pattern.compile("^[A-Za-z0-9_.:\\- ]{1,64}$");

    private final FalloutWorkQueueRepository repository;

    public FalloutWorkQueueService(FalloutWorkQueueRepository repository) {
        this.repository = repository;
    }

    public FalloutWorkQueueResponse list(
            String status, String queue, String errorCode, String journeyRole, String orderType,
            String search, String sort, int limit, int offset, int statsDays) {
        StatusGroup group = parseStatus(status);
        boolean oldestFirst = sort == null || sort.isBlank()
                ? group == StatusGroup.OPEN
                : "oldest".equalsIgnoreCase(sort.trim());
        FalloutWorkQueueRepository.Query q = new FalloutWorkQueueRepository.Query(
                group,
                safeValue(queue, "queue"),
                safeValue(errorCode, "errorCode"),
                parseRole(journeyRole),
                safeValue(orderType, "orderType"),
                safeSearch(search),
                oldestFirst,
                Math.max(1, Math.min(limit, MAX_LIMIT)),
                com.jeopardy.console.common.IndexedSearch.offset(offset));
        Instant statsSince = Instant.now().minus(Duration.ofDays(Math.max(1, Math.min(statsDays, 90))));
        return new FalloutWorkQueueResponse(
                repository.findItems(q),
                com.jeopardy.console.common.IndexedSearch.shown(repository.count(q)),
                q.limit(),
                q.offset(),
                repository.openFacet(q, "assigned_group"),
                repository.openFacet(q, "error_code"),
                repository.queueStats(statsSince),
                Instant.now());
    }

    static StatusGroup parseStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return StatusGroup.OPEN;
        }
        try {
            return StatusGroup.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid status '" + raw + "': expected OPEN, RESOLVED or ALL");
        }
    }

    static String parseRole(String raw) {
        if (raw == null || raw.isBlank() || "ALL".equalsIgnoreCase(raw.trim())) {
            return null;
        }
        String r = raw.trim().toUpperCase(Locale.ROOT);
        if (!"CUSTOMER".equals(r) && !"COMPANION".equals(r)) {
            throw new IllegalArgumentException("Invalid journeyRole '" + raw + "': expected CUSTOMER, COMPANION or ALL");
        }
        return r;
    }

    static String safeValue(String raw, String name) {
        if (raw == null || raw.isBlank() || "ALL".equalsIgnoreCase(raw.trim())) {
            return null;
        }
        String v = raw.trim();
        if (!SAFE_VALUE.matcher(v).matches()) {
            throw new IllegalArgumentException("Invalid " + name + " value");
        }
        return v;
    }

    static String safeSearch(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String v = raw.trim();
        if (!SAFE_SEARCH.matcher(v).matches()) {
            throw new IllegalArgumentException("Search may contain letters, digits, spaces and _ . : - (max 64)");
        }
        return v;
    }
}
