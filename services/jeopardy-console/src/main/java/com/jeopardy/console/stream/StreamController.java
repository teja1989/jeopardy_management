package com.jeopardy.console.stream;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Live updates over SSE (spec 005, FR-030): one route, one channel per request (customer, entity or ops alerts). */
@RestController
@RequestMapping("/api/v1")
public class StreamController {

    private final SseHub hub;

    public StreamController(SseHub hub) {
        this.hub = hub;
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestParam(required = false) String customerId,
                             @RequestParam(required = false) String entityKey,
                             @RequestParam(defaultValue = "false") boolean opsAlerts,
                             HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("X-Accel-Buffering", "no");
        if (customerId != null && !customerId.isBlank()) {
            return hub.subscribeCustomer(customerId.trim());
        }
        if (entityKey != null && !entityKey.isBlank()) {
            return hub.subscribeEntity(entityKey.trim());
        }
        if (opsAlerts) {
            return hub.subscribeOpsAlerts();
        }
        throw new IllegalArgumentException("one of customerId, entityKey or opsAlerts=true is required");
    }
}
