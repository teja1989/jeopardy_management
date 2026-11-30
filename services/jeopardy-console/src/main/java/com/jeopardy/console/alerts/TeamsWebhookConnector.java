package com.jeopardy.console.alerts;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Dispatches Microsoft Teams Adaptive Cards (and generic JSON webhooks) via standard
 * Java 21 {@link HttpClient}. Supports {@code dry-run://...} URLs for zero-risk local
 * testing and payload preview.
 */
@Component
public class TeamsWebhookConnector {

    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final int timeoutSeconds;

    private final java.util.List<String> allowedHostSuffixes;

    public TeamsWebhookConnector(
            ObjectMapper objectMapper,
            @Value("${jeopardy.alerts.http-timeout-seconds:10}") int timeoutSeconds,
            @Value("${jeopardy.console.alerts.allowed-hosts:webhook.office.com,logic.azure.com,environment.api.powerplatform.com}")
            java.util.List<String> allowedHostSuffixes) {
        this.objectMapper = objectMapper;
        this.allowedHostSuffixes = allowedHostSuffixes.stream().map(String::trim).filter(h -> !h.isEmpty())
                .map(h -> h.toLowerCase(java.util.Locale.ROOT)).toList();
        this.timeoutSeconds = Math.max(3, timeoutSeconds);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(this.timeoutSeconds))
                .build();
    }

    public record DeliveryOutcome(
            String status,
            Integer httpStatus,
            String errorMessage
    ) {}

    public DeliveryOutcome send(String webhookUrl, Map<String, Object> payload) {
        if (webhookUrl == null || webhookUrl.isBlank()) {
            return new DeliveryOutcome("FAILED", null, "Webhook URL is empty");
        }
        String trimmed = webhookUrl.trim();
        if (trimmed.startsWith("dry-run://")) {
            return new DeliveryOutcome("DRY_RUN", 200, null);
        }
        String problem = problem(trimmed);
        if (problem != null) {
            return new DeliveryOutcome("FAILED", null, problem);
        }

        try {
            String json = objectMapper.writeValueAsString(payload);
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(trimmed))
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();

            HttpResponse<String> res = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() >= 200 && res.statusCode() < 300) {
                return new DeliveryOutcome("SENT", res.statusCode(), null);
            }
            return new DeliveryOutcome(
                    "FAILED",
                    res.statusCode(),
                    "HTTP " + res.statusCode() + ": " + truncate(res.body(), 240));
        } catch (Exception ex) {
            return new DeliveryOutcome("FAILED", null, truncate(ex.getMessage(), 240));
        }
    }

    /**
     * Null when the URL may be called. Only https to an allowed host (Teams and Power Automate by default), so a
     * channel can't be pointed at an internal address (SSRF). Local development adds {@code localhost} to the list,
     * and only then is plain http accepted for it.
     */
    public String problem(String url) {
        if (url == null || url.isBlank()) {
            return "Webhook URL is empty";
        }
        if (url.startsWith("dry-run://")) {
            return null;
        }
        java.net.URI u;
        try {
            u = java.net.URI.create(url.trim());
        } catch (IllegalArgumentException e) {
            return "Webhook URL is not a valid URI";
        }
        String host = u.getHost() == null ? "" : u.getHost().toLowerCase(java.util.Locale.ROOT);
        boolean allowed = allowedHostSuffixes.stream().anyMatch(s -> host.equals(s) || host.endsWith("." + s));
        if (!allowed) {
            return "Webhook host " + host + " is not allowed (jeopardy.console.alerts.allowed-hosts)";
        }
        boolean local = host.equals("localhost") || host.equals("127.0.0.1");
        if (!"https".equalsIgnoreCase(u.getScheme()) && !(local && "http".equalsIgnoreCase(u.getScheme()))) {
            return "Webhook URL must use https";
        }
        return null;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
