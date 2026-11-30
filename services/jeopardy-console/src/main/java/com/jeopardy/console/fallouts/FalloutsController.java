package com.jeopardy.console.fallouts;

import com.jeopardy.console.auth.CurrentUser;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.Assignment;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.ClearRequest;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.MoveRequest;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.Overview;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.RuleChangeResult;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.RuleRequest;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.Team;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.TeamRequest;
import com.jeopardy.console.fallouts.routing.FalloutRoutingService;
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

/**
 * Fallout work queue, moves, teams and routing rules (spec 005, FR-020..FR-023). Reads: any signed-in user. Moving a
 * fallout: WRITE. Teams and routing rules: ADMIN.
 */
@RestController
@RequestMapping("/api/v1")
public class FalloutsController {

    private final FalloutWorkQueueService queue;
    private final FalloutRoutingService routing;

    public FalloutsController(FalloutWorkQueueService queue, FalloutRoutingService routing) {
        this.queue = queue;
        this.routing = routing;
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
        return this.queue.list(status, queue, errorCode, journeyRole, orderType, q, sort, limit, offset, statsDays);
    }

    /** Who owns the fallout, why, and the history of moves. */
    @GetMapping("/fallouts/{falloutId}")
    public Assignment fallout(@PathVariable String falloutId) {
        return routing.assignment(falloutId);
    }

    /** Moves an open fallout to another active team; {@code teamId: null} clears the move. A reason is required. */
    @PostMapping("/fallouts/{falloutId}/move")
    @PreAuthorize("hasRole('WRITE')")
    public Assignment move(@PathVariable String falloutId, @RequestBody MoveRequest request) {
        String actor = CurrentUser.name();
        if (request != null && request.teamId() == null) {
            return routing.clearManual(falloutId, new ClearRequest(request.reason()), actor);
        }
        return routing.move(falloutId, request, actor);
    }

    /** Active teams (the Move dialog). */
    @GetMapping("/teams")
    public List<Team> teams() {
        return routing.activeTeams();
    }

    /** Creates or changes a team. */
    @PutMapping("/teams/{teamId}")
    @PreAuthorize("hasRole('ADMIN')")
    public Team putTeam(@PathVariable String teamId, @RequestBody TeamRequest request) {
        String actor = CurrentUser.name();
        boolean exists = routing.overview().teams().stream().anyMatch(t -> t.teamId().equalsIgnoreCase(teamId.trim()));
        TeamRequest withId = new TeamRequest(teamId, request == null ? null : request.displayName(),
                request == null ? null : request.description(), request == null ? null : request.active());
        return exists ? routing.updateTeam(teamId, withId, actor) : routing.createTeam(withId, actor);
    }

    /** Teams, rules, milestones without a rule, and known error codes. */
    @GetMapping("/routing")
    @PreAuthorize("hasRole('ADMIN')")
    public Overview overview() {
        return routing.overview();
    }

    /** Creates ({@code ruleId = new}) or changes a rule; open fallouts not moved by hand are re-routed at once. */
    @PutMapping("/routing/rules/{ruleId}")
    @PreAuthorize("hasRole('ADMIN')")
    public RuleChangeResult putRule(@PathVariable String ruleId, @RequestBody RuleRequest request) {
        String actor = CurrentUser.name();
        return "new".equalsIgnoreCase(ruleId) ? routing.createRule(request, actor)
                : routing.updateRule(parseRuleId(ruleId), request, actor);
    }

    @DeleteMapping("/routing/rules/{ruleId}")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> deleteRule(@PathVariable String ruleId) {
        int moved = routing.deleteRule(parseRuleId(ruleId), CurrentUser.name());
        return Map.of("deleted", 1, "movedOpenFallouts", moved);
    }

    private static long parseRuleId(String raw) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("ruleId must be a number or 'new'");
        }
    }
}
