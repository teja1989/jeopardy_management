package com.jeopardy.console.journeys;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Orders and journeys (spec 005, FR-011..FR-014). Read-only: every signed-in user may call these. Four routes replace
 * the old API's eight tracker reads.
 */
@Validated
@RestController
@RequestMapping("/api/v1")
public class JourneysController {

    private static final Pattern DIMENSION_KEY = Pattern.compile("^[A-Za-z0-9_-]{1,64}$"); // no dots or $: the key becomes a MongoDB path

    private final TrackerService tracker;
    private final JourneyService journeys;
    private final WorkflowCatalog workflows;

    public JourneysController(TrackerService tracker, JourneyService journeys, WorkflowCatalog workflows) {
        this.tracker = tracker;
        this.journeys = journeys;
        this.workflows = workflows;
    }

    /** The order queue: one row per entity, every filter of the old tracker queue. */
    @GetMapping("/journeys")
    public QueueSearchResponse search(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String orderFamily,
            @RequestParam(required = false) String orderType,
            @RequestParam(required = false) String itemType,
            @RequestParam(required = false) String accountType,
            @RequestParam(required = false) String channel,
            @RequestParam(required = false) String region,
            @RequestParam(required = false) Boolean hasActiveFallout,
            @RequestParam(required = false) String errorCode,
            @RequestParam(required = false) String assignedQueue,
            @RequestParam(required = false) String customerId,
            @RequestParam(required = false) String milestone,
            @RequestParam(defaultValue = "ANY") String milestoneStatus,
            @RequestParam(defaultValue = "ALL") String journeyRole,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "attention") String sortBy,
            @RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit,
            @RequestParam(defaultValue = "0") @Min(0) @Max(100_000) int offset,
            @RequestParam Map<String, String> all) {
        return tracker.searchQueue(q, status, orderFamily, orderType, itemType, accountType, channel, region,
                hasActiveFallout, errorCode, assignedQueue, customerId, dimensions(all), instant(from), instant(to),
                sortBy, limit, offset, milestone, MilestoneStatusFilter.parse(milestoneStatus),
                JourneyScope.parse(journeyRole, JourneyScope.ALL));
    }

    @GetMapping("/journeys/histogram")
    public TimelineHistogramResponse histogram(
            @RequestParam(required = false) String orderFamily,
            @RequestParam(required = false) String orderType,
            @RequestParam(required = false) String itemType,
            @RequestParam(required = false) String accountType,
            @RequestParam(required = false) String channel,
            @RequestParam(required = false) String region,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "ALL") String journeyRole) {
        return tracker.getTimelineHistogram(orderFamily, orderType, itemType, accountType, channel, region, instant(from),
                instant(to), JourneyScope.parse(journeyRole, JourneyScope.ALL));
    }

    /**
     * One journey for any member key. {@code view=journey} (default): members, SLA, holds. {@code view=timeline}: the
     * entity's milestones, fallouts, cases, relationships and canonical events.
     */
    @GetMapping("/journeys/{key}")
    public Object journey(@PathVariable String key,
                          @RequestParam(defaultValue = "journey") String view,
                          @RequestParam(defaultValue = "false") boolean includeNoise,
                          @RequestParam(defaultValue = "200") @Min(0) @Max(1000) int rawLimit) {
        return "timeline".equalsIgnoreCase(view) ? tracker.getEntityTimeline(key, includeNoise, rawLimit) : journeys.getJourney(key);
    }

    /** A customer's orders ({@code view=orders}, default) or their journeys grouped ({@code view=journeys}). */
    @GetMapping("/customers/{customerId}")
    public Object customer(@PathVariable String customerId, @RequestParam(defaultValue = "orders") String view) {
        return "journeys".equalsIgnoreCase(view) ? tracker.getCustomerJourneys(customerId) : tracker.getCustomerOrders(customerId);
    }

    /** Active workflows of the latest publication (the tracker's upcoming stages). */
    @GetMapping("/workflows")
    public List<JourneyBlueprintRecord> workflows() {
        return workflows.findActiveBlueprints();
    }

    static Map<String, String> dimensions(Map<String, String> all) {
        Map<String, String> dims = new LinkedHashMap<>();
        if (all == null) {
            return dims;
        }
        all.entrySet().stream().filter(e -> e.getKey() != null && e.getKey().startsWith("dim."))
                .sorted(Map.Entry.comparingByKey()).forEach(e -> {
                    String key = e.getKey().substring(4);
                    if (!DIMENSION_KEY.matcher(key).matches()) {
                        throw new IllegalArgumentException("invalid dimension key: " + key);
                    }
                    if (e.getValue() != null && !e.getValue().isBlank()) {
                        dims.put(key, e.getValue().trim());
                    }
                });
        return dims;
    }

    static Instant instant(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.trim());
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid ISO-8601 timestamp: '" + raw + "'");
        }
    }
}
