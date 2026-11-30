package com.jeopardy.console.replay;

import com.jeopardy.console.common.ResourceNotFoundException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** The order timeline and "why" panel (spec 006, FR-012). Read-only: anyone signed in. */
@RestController
public class ExplainController {

    private final ExplainService explain;

    public ExplainController(ExplainService explain) {
        this.explain = explain;
    }

    /** @param entityKey the order or item; defaults to the journey's root order */
    @GetMapping("/api/v1/journeys/{key}/explain")
    public Map<String, Object> explain(@PathVariable String key, @RequestParam(required = false) String entityKey) {
        String target = entityKey == null || entityKey.isBlank() ? key : entityKey;
        Map<String, Object> out = explain.explain(target);
        if (!key.equals(out.get("journeyKey"))) {
            throw new ResourceNotFoundException("No tracked order or item " + target + " in journey " + key);
        }
        return out;
    }
}
