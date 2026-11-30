package com.jeopardy.console.alerts;

import com.jeopardy.console.auth.CurrentUser;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Teams alert channels, rules, delivery log and tests (spec 005, FR-033). ADMIN only. */
@RestController
@RequestMapping("/api/v1/alerts")
@PreAuthorize("hasRole('ADMIN')")
public class AlertsController {

    private final AlertRoutingService alerts;

    public AlertsController(AlertRoutingService alerts) {
        this.alerts = alerts;
    }

    @GetMapping("/channels")
    public List<AlertDtos.NotificationChannelDto> channels() {
        return alerts.listChannels();
    }

    /** Creates or changes a channel. Without {@code webhookUrl} an existing channel keeps its stored URL. */
    @PutMapping("/channels/{channelId}")
    public AlertDtos.NotificationChannelDto putChannel(@PathVariable String channelId,
                                                       @RequestBody AlertDtos.ChannelUpsertRequest r) {
        AlertDtos.ChannelUpsertRequest withId = new AlertDtos.ChannelUpsertRequest(channelId, r.name(), r.channelType(),
                r.webhookUrl(), r.config(), r.enabled());
        return alerts.saveChannel(withId, CurrentUser.name());
    }

    @DeleteMapping("/channels/{channelId}")
    public Map<String, Object> deleteChannel(@PathVariable String channelId) {
        return Map.of("deleted", alerts.deleteChannel(channelId), "channelId", channelId);
    }

    @GetMapping("/rules")
    public List<AlertDtos.AlertRoutingRuleDto> rules() {
        return alerts.listRules();
    }

    @PutMapping("/rules/{ruleId}")
    public AlertDtos.AlertRoutingRuleDto putRule(@PathVariable String ruleId, @RequestBody AlertDtos.RoutingRuleUpsertRequest r) {
        AlertDtos.RoutingRuleUpsertRequest withId = new AlertDtos.RoutingRuleUpsertRequest(ruleId, r.name(), r.priority(),
                r.match(), r.channelIds(), r.dedupeWindowMinutes(), r.quietHours(), r.enabled());
        return alerts.saveRule(withId, CurrentUser.name());
    }

    @DeleteMapping("/rules/{ruleId}")
    public Map<String, Object> deleteRule(@PathVariable String ruleId) {
        return Map.of("deleted", alerts.deleteRule(ruleId), "ruleId", ruleId);
    }

    @GetMapping("/deliveries")
    public List<AlertDtos.AlertDeliveryDto> deliveries(@RequestParam(defaultValue = "50") int limit) {
        return alerts.listDeliveries(limit);
    }

    /**
     * {@code {"channelId": "..."}} sends a test card to one channel. Otherwise the body is an order alert that runs
     * through the rules exactly as a real one (dedupe, quiet hours), which is what the old "simulate" did.
     */
    @PostMapping("/test")
    public List<AlertDtos.AlertDeliveryDto> test(@RequestBody Map<String, Object> body) {
        Object channelId = body.get("channelId");
        if (channelId instanceof String id && !id.isBlank() && body.get("entityKey") == null) {
            return List.of(alerts.sendTestNotification(id, CurrentUser.name()));
        }
        AlertDtos.OrderAlertEvent alert = new com.fasterxml.jackson.databind.ObjectMapper()
                .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                .convertValue(body, AlertDtos.OrderAlertEvent.class);
        return alerts.processOrderAlert(alert);
    }
}
