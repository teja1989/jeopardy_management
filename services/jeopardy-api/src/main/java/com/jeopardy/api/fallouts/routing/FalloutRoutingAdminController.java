package com.jeopardy.api.fallouts.routing;

import com.jeopardy.api.fallouts.routing.FalloutRoutingDtos.Overview;
import com.jeopardy.api.fallouts.routing.FalloutRoutingDtos.RuleChangeResult;
import com.jeopardy.api.fallouts.routing.FalloutRoutingDtos.RuleRequest;
import com.jeopardy.api.fallouts.routing.FalloutRoutingDtos.Team;
import com.jeopardy.api.fallouts.routing.FalloutRoutingDtos.TeamRequest;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Admin-only (guarded by AdminAuthFilter on /api/v1/admin/**): teams and milestone routing rules. */
@RestController
@RequestMapping("/api/v1/admin/fallout-routing")
public class FalloutRoutingAdminController {

    private final FalloutRoutingService service;

    public FalloutRoutingAdminController(FalloutRoutingService service) {
        this.service = service;
    }

    @GetMapping
    public Overview overview() {
        return service.overview();
    }

    @PostMapping("/teams")
    @ResponseStatus(HttpStatus.CREATED)
    public Team createTeam(@RequestBody TeamRequest request, HttpServletRequest http) {
        return service.createTeam(request, RoutingActor.of(http));
    }

    @PutMapping("/teams/{teamId}")
    public Team updateTeam(@PathVariable String teamId, @RequestBody TeamRequest request, HttpServletRequest http) {
        return service.updateTeam(teamId, request, RoutingActor.of(http));
    }

    @PostMapping("/rules")
    @ResponseStatus(HttpStatus.CREATED)
    public RuleChangeResult createRule(@RequestBody RuleRequest request, HttpServletRequest http) {
        return service.createRule(request, RoutingActor.of(http));
    }

    @PutMapping("/rules/{ruleId}")
    public RuleChangeResult updateRule(@PathVariable long ruleId, @RequestBody RuleRequest request, HttpServletRequest http) {
        return service.updateRule(ruleId, request, RoutingActor.of(http));
    }

    @DeleteMapping("/rules/{ruleId}")
    public Map<String, Object> deleteRule(@PathVariable long ruleId, HttpServletRequest http) {
        int moved = service.deleteRule(ruleId, RoutingActor.of(http));
        return Map.of("deleted", ruleId, "movedOpenFallouts", moved);
    }
}
