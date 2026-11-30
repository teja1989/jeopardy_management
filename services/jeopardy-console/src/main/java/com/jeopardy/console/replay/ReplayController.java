package com.jeopardy.console.replay;

import com.jeopardy.console.auth.CurrentUser;
import com.jeopardy.console.common.ConflictException;
import com.jeopardy.console.common.ResourceNotFoundException;
import com.jeopardy.engine.store.replay.ReplayJobStore;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Replay jobs (spec 006, FR-001, FR-004, FR-009, FR-011, FR-016). ADMIN only, every action: a dry-run reads up to
 * 10,000 journeys' events and its diffs show order data, so starting, reading and applying replays is an admin task. The engine runs the jobs; this only records requests and approvals, always as the signed-in user.
 */
@RestController
@RequestMapping("/api/v1/replay-jobs")
@PreAuthorize("hasRole('ADMIN')")
public class ReplayController {

    /** A dry-run request: {@code orders} or {@code filter}, not both. */
    public record ReplayRequest(List<String> orders, Map<String, Object> filter) {
    }

    private static final java.util.Set<String> FILTER_KEYS = java.util.Set.of("orderType", "blueprintId", "status",
            "breachedOnly", "createdFrom", "createdTo");

    private final ReplayJobStore jobs;
    private final int maxJourneys;

    public ReplayController(MongoDatabase db, @Value("${jeopardy.replay.max-journeys:10000}") int maxJourneys) {
        this.jobs = new ReplayJobStore(db);
        this.maxJourneys = maxJourneys;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@RequestBody ReplayRequest req) {
        Map<String, Object> filter = null;
        if (req.filter() != null && !req.filter().isEmpty()) {
            filter = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : req.filter().entrySet()) {
                if (!FILTER_KEYS.contains(e.getKey())) {
                    throw new IllegalArgumentException("unknown filter field '" + e.getKey() + "'; allowed: " + FILTER_KEYS);
                }
                Object v = e.getValue();
                if (v == null || String.valueOf(v).isBlank()) {
                    continue;
                }
                if (e.getKey().startsWith("created")) {
                    try {
                        v = Date.from(Instant.parse(String.valueOf(v)));
                    } catch (java.time.format.DateTimeParseException ex) {
                        throw new IllegalArgumentException("filter '" + e.getKey() + "' must be an ISO-8601 instant, e.g. 2026-11-01T00:00:00Z");
                    }
                } else if (e.getKey().equals("breachedOnly")) {
                    v = Boolean.parseBoolean(String.valueOf(v));
                } else if (String.valueOf(v).length() > 128) {
                    throw new IllegalArgumentException("filter '" + e.getKey() + "' is too long");
                }
                filter.put(e.getKey(), v);
            }
        }
        List<String> orders = req.orders() == null ? null
                : req.orders().stream().map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
        if (orders != null && orders.stream().anyMatch(o -> o.length() > 128)) {
            throw new IllegalArgumentException("order numbers are at most 128 characters");
        }
        return view(jobs.create(orders, filter, CurrentUser.name(), maxJourneys, new Date()));
    }

    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(defaultValue = "30") int limit) {
        return jobs.list(limit).stream().map(ReplayController::view).toList();
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable String id) {
        Document job = jobs.get(id);
        if (job == null) {
            throw new ResourceNotFoundException("Replay job not found: " + id);
        }
        return view(job);
    }

    @GetMapping("/{id}/diffs")
    public List<Document> diffs(@PathVariable String id, @RequestParam(defaultValue = "true") boolean changedOnly,
                                @RequestParam(defaultValue = "200") int limit) {
        return jobs.diffs(id, changedOnly, limit);
    }

    @PostMapping("/{id}/apply")
    public Map<String, Object> apply(@PathVariable String id) {
        if (jobs.get(id) == null) {
            throw new ResourceNotFoundException("Replay job not found: " + id);
        }
        if (!jobs.requestApply(id, CurrentUser.name(), new Date())) {
            throw new ConflictException("Only a finished dry-run (READY) can be applied");
        }
        return view(jobs.get(id));
    }

    static Map<String, Object> view(Document d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jobId", d.getString("_id"));
        for (String k : List.of("status", "selection", "maxJourneys", "bundleVersion", "requestedBy", "approvedBy", "dryRun", "applied", "error")) {
            m.put(k, d.get(k));
        }
        for (String k : List.of("createdAt", "dryRunFinishedAt", "approvedAt", "finishedAt")) {
            m.put(k, d.getDate(k) == null ? null : d.getDate(k).toInstant());
        }
        return m;
    }
}
