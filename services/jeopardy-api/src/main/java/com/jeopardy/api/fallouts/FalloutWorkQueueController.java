package com.jeopardy.api.fallouts;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Fallout work queue: the list ops agents work from. Open fallouts, oldest first by default, with order context,
 * repeat flag, linked incident and per-queue load/MTTR (all from PostgreSQL).
 */
@RestController
@RequestMapping("/api/v1")
public class FalloutWorkQueueController {

    private final FalloutWorkQueueService service;

    public FalloutWorkQueueController(FalloutWorkQueueService service) {
        this.service = service;
    }

    @GetMapping("/fallouts")
    public FalloutWorkQueueResponse list(
            @RequestParam(defaultValue = "OPEN") String status,
            @RequestParam(required = false) String queue,
            @RequestParam(required = false) String errorCode,
            @RequestParam(defaultValue = "ALL") String journeyRole,
            @RequestParam(required = false) String orderType,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String sort,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "7") int statsDays) {
        return service.list(status, queue, errorCode, journeyRole, orderType, q, sort, limit, offset, statsDays);
    }
}
