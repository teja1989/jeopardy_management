package com.jeopardy.console.breaches;

import com.mongodb.client.MongoDatabase;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** Live counts of milestones breached and still open (spec 005, FR-076). Read-only: anyone signed in. */
@RestController
public class BreachController {

    private final BreachCounts counts;

    public BreachController(MongoDatabase db, @Value("${jeopardy.console.routing.default-team:UNASSIGNED}") String defaultTeam) {
        this.counts = new BreachCounts(db, defaultTeam);
    }

    @GetMapping("/api/v1/breaches/open")
    public Map<String, Object> open() {
        BreachCounts.Counts c = counts.open();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("generatedAt", Instant.now());
        out.put("total", c.total());
        out.put("byMilestone", c.byMilestone());
        out.put("byTeam", c.byTeam());
        out.put("byOrderType", c.byOrderType());
        return out;
    }
}
