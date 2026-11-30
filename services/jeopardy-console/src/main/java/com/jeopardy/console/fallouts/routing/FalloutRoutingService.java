package com.jeopardy.console.fallouts.routing;

import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.Assignment;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.ClearRequest;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.MoveRequest;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.Overview;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.Rule;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.RuleChangeResult;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.RuleRequest;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.Team;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.TeamRequest;
import com.jeopardy.console.fallouts.routing.FalloutRoutingRepository.CurrentFallout;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * Admin-configurable fallout routing.
 *
 * <ul>
 *   <li>Teams are created/renamed/retired by admins. A team with routing rules cannot be retired.</li>
 *   <li>A rule maps a milestone template (and optionally one error code) to a team; the most specific rule wins and
 *       it overrides the queue carried by the event (including Flowable's assignedQueue).</li>
 *   <li>Rule changes move open fallouts immediately (each move is audited) and never rewrite resolved ones: their
 *       owner is frozen first, in the same transaction.</li>
 *   <li>A signed-in user can move one open fallout by hand, with a reason; that wins over rules until cleared.</li>
 * </ul>
 */
@Service
public class FalloutRoutingService {

    static final Pattern TEAM_ID = Pattern.compile("^[A-Z0-9][A-Z0-9_]{1,63}$");
    static final Pattern CODE = Pattern.compile("^[A-Za-z0-9_.:\\-]{1,128}$");
    static final int MAX_NAME = 128;
    static final int MAX_DESCRIPTION = 1000;
    static final int MIN_REASON = 3;
    static final int MAX_REASON = 500;

    private final FalloutRoutingRepository repository;
    private final String defaultTeam;

    public FalloutRoutingService(FalloutRoutingRepository repository,
                                 @org.springframework.beans.factory.annotation.Value("${jeopardy.console.routing.default-team:UNASSIGNED}")
                                 String defaultTeam) {
        this.repository = repository;
        this.defaultTeam = defaultTeam;
    }

    // ---------------------------------------------------------------- reads

    public Overview overview() {
        return new Overview(repository.listTeams(), repository.listRules(), repository.uncovered(),
                repository.milestones(), repository.knownErrorCodes());
    }

    public List<Team> activeTeams() {
        return repository.listTeams().stream().filter(Team::active).toList();
    }

    public Assignment assignment(String falloutId) {
        String id = code(falloutId, "falloutId");
        CurrentFallout current = repository.currentFallout(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Fallout " + id + " not found"));
        Map<String, String> names = repository.teamNames();
        return new Assignment(id, current.team(), names.get(current.team()), current.source(), current.eventQueue(),
                repository.history(id));
    }

    // ---------------------------------------------------------------- teams

    public Team createTeam(TeamRequest request, String actor) {
        if (request == null) {
            throw new IllegalArgumentException("Request body is required");
        }
        String teamId = teamId(request.teamId());
        String name = requiredText(request.displayName(), "displayName", MAX_NAME);
        String description = optionalText(request.description(), "description", MAX_DESCRIPTION);
        if (repository.teamExists(teamId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Team " + teamId + " already exists");
        }
        repository.insertTeam(teamId, name, description, request.active() == null || request.active(), actor);
        return repository.findTeam(teamId).orElseThrow();
    }

    public Team updateTeam(String rawTeamId, TeamRequest request, String actor) {
        if (request == null) {
            throw new IllegalArgumentException("Request body is required");
        }
        String teamId = teamId(rawTeamId);
        Team existing = repository.findTeam(teamId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Team " + teamId + " not found"));
        String name = request.displayName() == null ? existing.displayName()
                : requiredText(request.displayName(), "displayName", MAX_NAME);
        String description = request.description() == null ? existing.description()
                : optionalText(request.description(), "description", MAX_DESCRIPTION);
        boolean active = request.active() == null ? existing.active() : request.active();
        if (existing.active() && !active) {
            long rules = repository.countRulesForTeam(teamId);
            if (rules > 0) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Team " + teamId + " still owns " + rules
                        + " routing rule(s); point them to another team before retiring it");
            }
        }
        repository.updateTeam(teamId, name, description, active, actor);
        return repository.findTeam(teamId).orElseThrow();
    }

    // ---------------------------------------------------------------- rules

    public RuleChangeResult createRule(RuleRequest request, String actor) {
        ValidRule rule = validRule(request);
        if (repository.findRuleId(rule.templateId(), rule.errorCode()).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A rule for " + describe(rule) + " already exists");
        }
        long ruleId = repository.insertRule(rule.templateId(), rule.errorCode(), rule.teamId(), actor);
        int moved = repository.reroute(Set.of(rule.templateId()), ruleId, actor, defaultTeam);
        return new RuleChangeResult(repository.findRule(ruleId).orElseThrow(), moved);
    }

    public RuleChangeResult updateRule(long ruleId, RuleRequest request, String actor) {
        ValidRule rule = validRule(request);
        String oldTemplate = repository.ruleTemplate(ruleId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Rule " + ruleId + " not found"));
        repository.findRuleId(rule.templateId(), rule.errorCode())
                .filter(other -> other != ruleId)
                .ifPresent(other -> {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "A rule for " + describe(rule) + " already exists");
                });
        Set<String> templates = new LinkedHashSet<>(List.of(oldTemplate, rule.templateId()));
        repository.updateRule(ruleId, rule.templateId(), rule.errorCode(), rule.teamId(), actor);
        int moved = repository.reroute(templates, ruleId, actor, defaultTeam);
        return new RuleChangeResult(repository.findRule(ruleId).orElseThrow(), moved);
    }

    public int deleteRule(long ruleId, String actor) {
        String template = repository.ruleTemplate(ruleId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Rule " + ruleId + " not found"));
        repository.deleteRule(ruleId);
        return repository.reroute(Set.of(template), ruleId, actor, defaultTeam);
    }

    // ---------------------------------------------------------------- manual moves

    public Assignment move(String rawFalloutId, MoveRequest request, String actor) {
        if (request == null) {
            throw new IllegalArgumentException("Request body is required");
        }
        String falloutId = code(rawFalloutId, "falloutId");
        String teamId = teamId(request.teamId());
        String reason = reason(request.reason());
        CurrentFallout current = openFallout(falloutId);
        if (!repository.teamActive(teamId)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Team " + teamId + " is not an active team");
        }
        if (teamId.equals(current.team()) && "MANUAL".equals(current.source())) {
            return assignment(falloutId);
        }
        repository.move(current, teamId, reason, actor);
        return assignment(falloutId);
    }

    /** Drops a manual move so the fallout follows routing rules again. */
    public Assignment clearManual(String rawFalloutId, ClearRequest request, String actor) {
        String falloutId = code(rawFalloutId, "falloutId");
        String reason = reason(request == null ? null : request.reason());
        CurrentFallout current = openFallout(falloutId);
        if (!"MANUAL".equals(current.source())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Fallout " + falloutId + " was not moved by hand");
        }
        repository.clearMove(current, reason, actor);
        return assignment(falloutId);
    }

    private CurrentFallout openFallout(String falloutId) {
        CurrentFallout current = repository.currentFallout(falloutId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Fallout " + falloutId + " not found"));
        if (!current.open()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Fallout " + falloutId + " is " + current.status() + "; only open fallouts can change team");
        }
        return current;
    }

    // ---------------------------------------------------------------- validation

    private record ValidRule(String templateId, String errorCode, String teamId) {
    }

    private ValidRule validRule(RuleRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Request body is required");
        }
        String templateId = code(request.templateId(), "templateId");
        String errorCode = request.errorCode() == null || request.errorCode().isBlank()
                ? null : code(request.errorCode().trim(), "errorCode");
        String teamId = teamId(request.teamId());
        if (!repository.milestoneKnown(templateId)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Unknown milestone " + templateId);
        }
        if (!repository.teamActive(teamId)) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "Team " + teamId + " is not an active team");
        }
        return new ValidRule(templateId, errorCode, teamId);
    }

    private static String describe(ValidRule rule) {
        return rule.templateId() + (rule.errorCode() == null ? " (any error)" : " + " + rule.errorCode());
    }

    static String teamId(String raw) {
        String v = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (!TEAM_ID.matcher(v).matches()) {
            throw new IllegalArgumentException("teamId must be 2-64 characters: A-Z, 0-9 and _ (e.g. PARTNER_OPS)");
        }
        return v;
    }

    static String code(String raw, String field) {
        String v = raw == null ? "" : raw.trim();
        if (!CODE.matcher(v).matches()) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return v;
    }

    static String reason(String raw) {
        String v = raw == null ? "" : raw.strip();
        if (v.length() < MIN_REASON || v.length() > MAX_REASON || hasControlChars(v)) {
            throw new IllegalArgumentException("A reason of " + MIN_REASON + "-" + MAX_REASON + " characters is required");
        }
        return v;
    }

    static String requiredText(String raw, String field, int max) {
        String v = raw == null ? "" : raw.strip();
        if (v.isEmpty() || v.length() > max || hasControlChars(v)) {
            throw new IllegalArgumentException(field + " is required (max " + max + " characters)");
        }
        return v;
    }

    static String optionalText(String raw, String field, int max) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String v = raw.strip();
        if (v.length() > max || hasControlChars(v.replace("\n", ""))) {
            throw new IllegalArgumentException(field + " is too long (max " + max + " characters)");
        }
        return v;
    }

    private static boolean hasControlChars(String v) {
        return v.chars().anyMatch(c -> c < 0x20 || c == 0x7f);
    }
}
