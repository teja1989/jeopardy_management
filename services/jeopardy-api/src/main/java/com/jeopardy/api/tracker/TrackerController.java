package com.jeopardy.api.tracker;

import com.jeopardy.api.admin.AdminConfigService;
import com.jeopardy.api.admin.dto.JourneyBlueprintRecord;
import com.jeopardy.api.analytics.AnalyticsQueryBuilder;
import com.jeopardy.api.analytics.JourneyScope;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;
import java.util.Map;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/v1")
public class TrackerController {

    private final TrackerService trackerService;
    private final AdminConfigService adminConfigService;
    private final AnalyticsQueryBuilder analyticsQueryBuilder;
    private final JourneyService journeyService;

    public TrackerController(
            TrackerService trackerService,
            AdminConfigService adminConfigService,
            AnalyticsQueryBuilder analyticsQueryBuilder,
            JourneyService journeyService) {
        this.trackerService = trackerService;
        this.adminConfigService = adminConfigService;
        this.analyticsQueryBuilder = analyticsQueryBuilder;
        this.journeyService = journeyService;
    }

    /**
     * Customer journey for any member key (order, line item or companion such as INS-77301): the anchor order,
     * its items and companions, each measured on its own SLA, plus the journey-level SLA and what is holding it.
     */
    @GetMapping("/journeys/{entityKey}")
    public JourneyResponse getJourney(@PathVariable String entityKey) {
        return journeyService.getJourney(entityKey);
    }

    /**
     * Read-only public blueprint catalog for rendering Order Tracker upcoming stages
     * without requiring Workflow Studio Admin authentication.
     */
    @GetMapping("/tracker/blueprints")
    public List<JourneyBlueprintRecord> listPublicTrackerBlueprints() {
        return adminConfigService.listActiveBlueprints();
    }

    @GetMapping("/tracker/queue")
    public QueueSearchResponse searchQueue(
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
            @RequestParam(required = false) String milestoneTemplateId,
            @RequestParam(defaultValue = "ANY") String milestoneStatus,
            @RequestParam(defaultValue = "ALL") String journeyRole,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "attention") String sortBy,
            @RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit,
            @RequestParam(defaultValue = "0") @Min(0) @Max(100_000) int offset,
            @RequestParam Map<String, String> allQueryParams) {
        Map<String, String> dims = analyticsQueryBuilder.extractAndValidateDimensions(allQueryParams);
        String effectiveMilestone = (milestone != null && !milestone.isBlank())
                ? milestone
                : milestoneTemplateId;
        return trackerService.searchQueue(
                q, status, orderFamily, orderType, itemType, accountType, channel, region,
                hasActiveFallout, errorCode, assignedQueue, customerId, dims, parseInstant(from), parseInstant(to),
                sortBy, limit, offset,
                effectiveMilestone,
                MilestoneStatusFilter.parse(milestoneStatus),
                JourneyScope.parse(journeyRole, JourneyScope.ALL));
    }

    @GetMapping("/tracker/timeline-histogram")
    public TimelineHistogramResponse getTimelineHistogram(
            @RequestParam(required = false) String orderFamily,
            @RequestParam(required = false) String orderType,
            @RequestParam(required = false) String itemType,
            @RequestParam(required = false) String accountType,
            @RequestParam(required = false) String channel,
            @RequestParam(required = false) String region,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(defaultValue = "ALL") String journeyRole) {
        // ALL by default: this also backs the Orders page, which lists companions (linked to their parent).
        // The Overview passes journeyRole=CUSTOMER so companions do not inflate order volume (ADR-013).
        return trackerService.getTimelineHistogram(
                orderFamily, orderType, itemType, accountType, channel, region,
                parseInstant(from), parseInstant(to),
                JourneyScope.parse(journeyRole, JourneyScope.ALL));
    }

    private static java.time.Instant parseInstant(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return java.time.Instant.parse(raw.trim());
        } catch (Exception ex) {
            throw new IllegalArgumentException("Invalid ISO-8601 timestamp: '" + raw + "'");
        }
    }

    @GetMapping("/customers/{customerId}/journeys")
    public CustomerJourneyResponse getCustomerJourneys(@PathVariable String customerId) {
        return trackerService.getCustomerJourneys(customerId);
    }

    /**
     * Clean Account / Customer Order Directory: returns all distinct Orders placed by this
     * account with rolled-up status, line-item counts, and linked companion BPMN counts.
     */
    @GetMapping("/customers/{customerId}/orders")
    public CustomerOrdersResponse getCustomerOrders(@PathVariable String customerId) {
        return trackerService.getCustomerOrders(customerId);
    }

    @GetMapping("/entities/{entityKey}/timeline")
    public EntityTimelineResponse getEntityTimeline(
            @PathVariable String entityKey,
            @RequestParam(defaultValue = "false") boolean includeNoise,
            @RequestParam(defaultValue = "200") @Min(0) @Max(1000) int rawLimit) {
        return trackerService.getEntityTimeline(entityKey, includeNoise, rawLimit);
    }

    /**
     * Lightweight consumer-facing Order Status API by orderId (pure PostgreSQL &lt;10ms).
     * Returns only current milestone position, completion progress, and blocking issue summary.
     */
    @GetMapping("/orders/{orderId}/status")
    public OrderStatusResponse getOrderStatus(@PathVariable String orderId) {
        return trackerService.getOrderStatus(orderId);
    }
}
