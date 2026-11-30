package com.jeopardy.console.alerts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jeopardy.console.common.ConsoleKafka;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.errors.WakeupException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * Teams delivery of paging alerts (spec 005, FR-031). One shared consumer group across console instances, so each alert
 * is handled by exactly one of them. Only {@code opsAlert: true} messages count: a live update about an alerting
 * milestone also says {@code eventType: JEOPARDY_ALERT} and must never reach Teams (004 research). Offsets are
 * committed after each batch is handled; a redelivered alert is caught by the dedupe window in {@code alert_deliveries}.
 */
@Component
public class AlertConsumer implements SmartLifecycle, Runnable {

    private static final Logger log = LoggerFactory.getLogger(AlertConsumer.class);
    public static final String GROUP = "jeopardy-console-alerts";

    private final ConsoleKafka kafka;
    private final AlertRoutingService alertRoutingService;
    private final ObjectMapper objectMapper;
    private volatile boolean running;
    private volatile KafkaConsumer<String, String> consumer;

    public AlertConsumer(ConsoleKafka kafka, AlertRoutingService alertRoutingService, ObjectMapper objectMapper) {
        this.kafka = kafka;
        this.alertRoutingService = alertRoutingService;
        this.objectMapper = objectMapper;
    }

    @Override
    public void run() {
        while (running) {
            try (KafkaConsumer<String, String> c = new KafkaConsumer<>(kafka.grouped(GROUP, "console-alerts"))) {
                consumer = c;
                c.subscribe(List.of(kafka.notificationsTopic()));
                while (running) {
                    ConsumerRecords<String, String> records = c.poll(Duration.ofMillis(500));
                    for (ConsumerRecord<String, String> r : records) {
                        handle(r.value());
                    }
                    if (!records.isEmpty()) {
                        c.commitSync();
                    }
                }
            } catch (WakeupException e) {
                return;
            } catch (RuntimeException e) {
                if (!running) {
                    return;
                }
                log.warn("Alert consumer failed, restarting in 5 s: {}", e.toString());
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /** @return the parsed alert when the message is a paging alert, else null (and nothing is sent) */
    AlertDtos.OrderAlertEvent handle(String message) {
        if (message == null || message.isBlank()) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(message);
            if (root == null || !root.isObject() || !root.path("opsAlert").asBoolean(false)) {
                return null;
            }
            String entityKey = firstText(root, "entityKey", "entity_key");
            if (entityKey == null) {
                return null;
            }

            AlertDtos.OrderAlertEvent event = new AlertDtos.OrderAlertEvent(
                    entityKey,
                    firstText(root, "customerId", "customer_id"),
                    firstText(root, "orderType", "order_type"),
                    firstText(root, "itemType", "item_type"),
                    firstText(root, "accountType", "account_type"),
                    firstText(root, "milestoneId", "milestone_id"),
                    firstText(root, "templateId", "template_id"),
                    firstText(root, "displayName", "display_name"),
                    firstText(root, "severity", "jeopardySeverity", "jeopardy_severity", "status"),
                    firstText(root, "status", "falloutStatus", "fallout_status"),
                    firstText(root, "errorCode", "error_code", "lastErrorCode"),
                    firstText(root, "assignedQueue", "assigned_group", "assignedGroup"),
                    firstText(root, "message", "summary", "reason"));

            alertRoutingService.processOrderAlert(event);
            return event;
        } catch (Exception ex) {
            log.warn("Failed dispatching Teams alert: {}", ex.getMessage());
            return null;
        }
    }

    @Override
    public synchronized void start() {
        if (!kafka.enabled() || running) {
            return;
        }
        running = true;
        Thread t = new Thread(this, "alert-consumer");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public synchronized void stop() {
        running = false;
        KafkaConsumer<String, String> c = consumer;
        if (c != null) {
            c.wakeup();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private static String firstText(JsonNode node, String... names) {
        for (String n : names) {
            JsonNode child = node.get(n);
            if (child != null && !child.isNull()) {
                String txt = child.asText();
                if (!txt.isBlank()) {
                    return txt.trim();
                }
            }
        }
        return null;
    }
}
