package com.jeopardy.api.fallouts.routing;

import com.jeopardy.api.fallouts.routing.FalloutRoutingDtos.Assignment;
import com.jeopardy.api.fallouts.routing.FalloutRoutingDtos.ClearRequest;
import com.jeopardy.api.fallouts.routing.FalloutRoutingDtos.MoveRequest;
import com.jeopardy.api.fallouts.routing.FalloutRoutingDtos.Team;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Reads are open like the rest of the tracker. Moves live under /api/v1/ops/**, which AdminAuthFilter restricts
 * to signed-in admins or operators (Jeopardy.Operator) with the same CSRF checks as admin mutations.
 */
@RestController
@RequestMapping("/api/v1")
public class FalloutAssignmentController {

    private final FalloutRoutingService service;

    public FalloutAssignmentController(FalloutRoutingService service) {
        this.service = service;
    }

    @GetMapping("/fallout-teams")
    public List<Team> activeTeams() {
        return service.activeTeams();
    }

    @GetMapping("/fallouts/{falloutId}/assignment")
    public Assignment assignment(@PathVariable String falloutId) {
        return service.assignment(falloutId);
    }

    @PostMapping("/ops/fallouts/{falloutId}/assignment")
    public Assignment move(@PathVariable String falloutId, @RequestBody MoveRequest request, HttpServletRequest http) {
        return service.move(falloutId, request, RoutingActor.of(http));
    }

    @DeleteMapping("/ops/fallouts/{falloutId}/assignment")
    public Assignment clear(@PathVariable String falloutId, @RequestBody(required = false) ClearRequest request,
                            HttpServletRequest http) {
        return service.clearManual(falloutId, request, RoutingActor.of(http));
    }
}
