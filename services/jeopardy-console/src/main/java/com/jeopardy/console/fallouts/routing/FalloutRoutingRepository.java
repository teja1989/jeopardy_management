package com.jeopardy.console.fallouts.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.jeopardy.console.fallouts.FalloutWorkQueueRepository;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.AssignmentEvent;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.Milestone;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.Rule;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.Team;
import com.jeopardy.console.fallouts.routing.FalloutRoutingDtos.UncoveredMilestone;
import com.jeopardy.console.journeys.JourneyBlueprintRecord;
import com.jeopardy.console.journeys.WorkflowCatalog;
import com.jeopardy.engine.store.engine.RoutingTable;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.client.ClientSession;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Accumulators;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Teams, routing rules and fallout moves on MongoDB (spec 005, FR-021..FR-023). The engine routes a fallout once, when
 * it is stored (004/FR-021); this repository changes {@code fallouts.team} only for console actions: a manual move,
 * clearing it, or a rule change re-routing open fallouts that were not moved by hand.
 */
@Repository
public class FalloutRoutingRepository {

    /** Rules are stored with errorCode "*" for "any error", which is what the engine's RoutingTable reads. */
    static final String ANY = RoutingTable.WILDCARD;

    private final MongoClient client;
    private final MongoDatabase db;
    private final MongoCollection<Document> teams;
    private final MongoCollection<Document> rules;
    private final MongoCollection<Document> fallouts;
    private final MongoCollection<Document> events;
    private final WorkflowCatalog workflows;

    public FalloutRoutingRepository(MongoClient client, MongoDatabase db, WorkflowCatalog workflows) {
        this.client = client;
        this.db = db;
        this.teams = db.getCollection("teams");
        this.rules = db.getCollection("routing_rules");
        this.fallouts = db.getCollection("fallouts");
        this.events = db.getCollection("assignment_events");
        this.workflows = workflows;
    }

    public record CurrentFallout(String id, String falloutId, String status, String templateId, String errorCode,
                                 String eventQueue, String team, String source) {
        public boolean open() {
            return "OPEN".equals(status);
        }
    }

    // ---------------------------------------------------------------- teams

    public List<Team> listTeams() {
        Map<String, Long> open = countBy(Filters.eq("status", "OPEN"), "$team");
        Map<String, Long> ruleCounts = new HashMap<>();
        rules.aggregate(List.of(Aggregates.group("$teamId", Accumulators.sum("n", 1))))
                .forEach(d -> ruleCounts.put(d.getString("_id"), d.get("n", Number.class).longValue()));
        List<Team> out = new ArrayList<>();
        for (Document t : teams.find().sort(Sorts.ascending("_id"))) {
            String id = String.valueOf(t.get("_id"));
            out.add(team(t, open.getOrDefault(id, 0L), ruleCounts.getOrDefault(id, 0L)));
        }
        return out;
    }

    public Optional<Team> findTeam(String teamId) {
        return listTeams().stream().filter(t -> t.teamId().equals(teamId)).findFirst();
    }

    public boolean teamExists(String teamId) {
        return teams.countDocuments(Filters.eq("_id", teamId)) > 0;
    }

    public boolean teamActive(String teamId) {
        return teams.countDocuments(Filters.and(Filters.eq("_id", teamId), Filters.ne("active", false))) > 0;
    }

    public void insertTeam(String teamId, String displayName, String description, boolean active, String actor) {
        Document d = new Document("_id", teamId).append("displayName", displayName).append("active", active)
                .append("updatedBy", actor).append("updatedAt", new Date());
        if (description != null) {
            d.append("description", description);
        }
        teams.insertOne(d);
    }

    public void updateTeam(String teamId, String displayName, String description, boolean active, String actor) {
        teams.updateOne(Filters.eq("_id", teamId), Updates.combine(Updates.set("displayName", displayName),
                description == null ? Updates.unset("description") : Updates.set("description", description),
                Updates.set("active", active), Updates.set("updatedBy", actor), Updates.set("updatedAt", new Date())));
    }

    public long countRulesForTeam(String teamId) {
        return rules.countDocuments(Filters.eq("teamId", teamId));
    }

    public Map<String, String> teamNames() {
        Map<String, String> names = new HashMap<>();
        teams.find().forEach(t -> names.put(String.valueOf(t.get("_id")), t.getString("displayName")));
        return names;
    }

    // ---------------------------------------------------------------- rules

    public List<Rule> listRules() {
        Map<String, String> names = teamNames();
        Map<String, String> milestoneNames = milestoneNames();
        List<Rule> out = new ArrayList<>();
        for (Document r : rules.find().sort(Sorts.ascending("templateId", "errorCode"))) {
            String code = ANY.equals(r.getString("errorCode")) ? null : r.getString("errorCode");
            Bson open = Filters.and(Filters.eq("status", "OPEN"), Filters.eq("templateId", r.getString("templateId")),
                    Filters.eq("team", r.getString("teamId")));
            if (code != null) {
                open = Filters.and(open, Filters.eq("errorCode", code));
            }
            out.add(new Rule(r.get("_id", Number.class).longValue(), r.getString("templateId"),
                    milestoneNames.get(r.getString("templateId")), code, r.getString("teamId"), names.get(r.getString("teamId")),
                    fallouts.countDocuments(open), r.getString("updatedBy"), instant(r.getDate("updatedAt"))));
        }
        return out;
    }

    public Optional<Rule> findRule(long ruleId) {
        return listRules().stream().filter(r -> r.ruleId() == ruleId).findFirst();
    }

    public Optional<Long> findRuleId(String templateId, String errorCode) {
        Document d = rules.find(Filters.and(Filters.eq("templateId", templateId),
                Filters.eq("errorCode", errorCode == null ? ANY : errorCode))).first();
        return Optional.ofNullable(d).map(x -> x.get("_id", Number.class).longValue());
    }

    /** Rule IDs are numbers (the UI addresses rules by number): time-based, retried on the rare collision. */
    public long insertRule(String templateId, String errorCode, String teamId, String actor) {
        for (int attempt = 0; attempt < 5; attempt++) {
            long id = System.currentTimeMillis() * 10 + attempt;
            try {
                rules.insertOne(new Document("_id", id).append("templateId", templateId)
                        .append("errorCode", errorCode == null ? ANY : errorCode).append("teamId", teamId)
                        .append("updatedBy", actor).append("updatedAt", new Date()));
                return id;
            } catch (MongoWriteException e) {
                if (e.getError().getCategory() != ErrorCategory.DUPLICATE_KEY) {
                    throw e;
                }
                if (findRuleId(templateId, errorCode).isPresent()) {
                    throw e; // the (template, error code) pair is taken, not the ID
                }
            }
        }
        throw new IllegalStateException("could not allocate a rule ID");
    }

    public void updateRule(long ruleId, String templateId, String errorCode, String teamId, String actor) {
        rules.updateOne(Filters.eq("_id", ruleId), Updates.combine(Updates.set("templateId", templateId),
                Updates.set("errorCode", errorCode == null ? ANY : errorCode), Updates.set("teamId", teamId),
                Updates.set("updatedBy", actor), Updates.set("updatedAt", new Date())));
    }

    public void deleteRule(long ruleId) {
        rules.deleteOne(Filters.eq("_id", ruleId));
    }

    public Optional<String> ruleTemplate(long ruleId) {
        Document d = rules.find(Filters.eq("_id", ruleId)).first();
        return Optional.ofNullable(d).map(x -> x.getString("templateId"));
    }

    /**
     * Re-routes the open fallouts of these templates that were not moved by hand, with the rules as they are now, and
     * records every change. Resolved fallouts never change. @return how many moved
     */
    public int reroute(Collection<String> templateIds, Long ruleId, String actor, String defaultTeam) {
        RoutingTable table = RoutingTable.load(db, defaultTeam);
        int moved = 0;
        for (Document f : fallouts.find(Filters.and(Filters.eq("status", "OPEN"), Filters.in("templateId", templateIds),
                Filters.exists("movedBy", false)))) {
            RoutingTable.Route route = table.route(f.getString("templateId"), f.getString("errorCode"), f.getString("assignedQueue"));
            String from = f.getString("team");
            if (route.team().equals(from)) {
                continue;
            }
            try (ClientSession s = client.startSession()) {
                s.withTransaction(() -> {
                    fallouts.updateOne(s, Filters.and(Filters.eq("_id", f.get("_id")), Filters.eq("team", from)),
                            Updates.combine(Updates.set("team", route.team()), Updates.set("routedTeam", route.team()),
                                    Updates.set("routedBy", route.routedBy().name()), Updates.set("updatedAt", new Date())));
                    insertEvent(s, f.getString("falloutId"), from, route.team(), "RULE_CHANGE", ruleId, "Routing rule changed", actor);
                    return null;
                });
            }
            moved++;
        }
        return moved;
    }

    // ---------------------------------------------------------------- overview helpers

    public List<UncoveredMilestone> uncovered() {
        Set<String> covered = new TreeSet<>();
        rules.find().forEach(r -> covered.add(r.getString("templateId")));
        Map<String, String> names = milestoneNames();
        List<UncoveredMilestone> out = new ArrayList<>();
        for (Document d : fallouts.aggregate(List.of(Aggregates.match(Filters.eq("status", "OPEN")),
                Aggregates.group("$templateId", Accumulators.sum("n", 1), Accumulators.addToSet("teams", "$team")),
                Aggregates.sort(Sorts.descending("n"))))) {
            String template = d.getString("_id");
            if (template != null && !covered.contains(template)) {
                out.add(new UncoveredMilestone(template, names.get(template), d.get("n", Number.class).longValue(),
                        d.getList("teams", String.class, List.of()).stream().sorted().toList()));
            }
        }
        return out;
    }

    public List<Milestone> milestones() {
        Map<String, String> names = new LinkedHashMap<>();
        Map<String, Set<String>> steps = new LinkedHashMap<>();
        for (JourneyBlueprintRecord bp : workflows.findActiveBlueprints()) {
            JsonNode def = bp.definition();
            for (JsonNode step : def.path("steps")) {
                String template = step.path("useTemplate").asText(step.path("templateId").asText(null));
                if (template == null || template.isBlank()) {
                    continue;
                }
                names.putIfAbsent(template, step.path("displayName").asText(template));
                steps.computeIfAbsent(template, t -> new LinkedHashSet<>())
                        .add(def.path("displayName").asText(bp.blueprintId()) + " → " + step.path("displayName").asText(template));
            }
        }
        List<Milestone> out = new ArrayList<>();
        names.forEach((t, n) -> out.add(new Milestone(t, n, List.copyOf(steps.get(t)))));
        out.sort((a, b) -> a.templateId().compareTo(b.templateId()));
        return out;
    }

    public boolean milestoneKnown(String templateId) {
        return milestoneNames().containsKey(templateId) || fallouts.countDocuments(Filters.eq("templateId", templateId)) > 0;
    }

    public List<String> knownErrorCodes() {
        return fallouts.distinct("errorCode", Filters.exists("errorCode"), String.class).into(new ArrayList<>())
                .stream().sorted().limit(500).toList();
    }

    // ---------------------------------------------------------------- one fallout

    public void insertEvent(ClientSession s, String falloutId, String fromTeam, String toTeam, String source, Long ruleId,
                            String reason, String actor) {
        Document e = new Document("falloutId", falloutId).append("source", source).append("actor", actor)
                .append("occurredAt", new Date());
        put(e, "fromTeam", fromTeam);
        put(e, "toTeam", toTeam);
        put(e, "ruleId", ruleId);
        put(e, "reason", reason);
        if (s == null) {
            events.insertOne(e);
        } else {
            events.insertOne(s, e);
        }
    }

    public Optional<CurrentFallout> currentFallout(String falloutId) {
        Document f = fallouts.find(Filters.eq("falloutId", falloutId)).sort(Sorts.descending("updatedAt")).first();
        return Optional.ofNullable(f).map(x -> new CurrentFallout(String.valueOf(x.get("_id")), x.getString("falloutId"),
                x.getString("status"), x.getString("templateId"), x.getString("errorCode"), x.getString("assignedQueue"),
                x.getString("team"), FalloutWorkQueueRepository.source(x)));
    }

    /** Moves a fallout by hand, in one transaction with its assignment event (FR-022). */
    public void move(CurrentFallout current, String teamId, String reason, String actor) {
        try (ClientSession s = client.startSession()) {
            s.withTransaction(() -> {
                fallouts.updateOne(s, Filters.eq("_id", current.id()), Updates.combine(Updates.set("team", teamId),
                        Updates.set("movedBy", actor), Updates.set("movedAt", new Date()), Updates.set("moveReason", reason),
                        Updates.set("updatedAt", new Date())));
                insertEvent(s, current.falloutId(), current.team(), teamId, "MANUAL", null, reason, actor);
                return null;
            });
        }
    }

    /** Clears a manual move: back to the team the engine routed it to. @return that team */
    public String clearMove(CurrentFallout current, String reason, String actor) {
        Document f = fallouts.find(Filters.eq("_id", current.id())).first();
        String routed = f == null ? null : f.getString("routedTeam");
        String back = routed != null ? routed : current.eventQueue();
        try (ClientSession s = client.startSession()) {
            s.withTransaction(() -> {
                fallouts.updateOne(s, Filters.eq("_id", current.id()), Updates.combine(
                        back == null ? Updates.unset("team") : Updates.set("team", back), Updates.unset("movedBy"),
                        Updates.unset("movedAt"), Updates.unset("moveReason"), Updates.set("updatedAt", new Date())));
                insertEvent(s, current.falloutId(), current.team(), back, "MANUAL_CLEAR", null, reason, actor);
                return null;
            });
        }
        return back;
    }

    public List<AssignmentEvent> history(String falloutId) {
        List<AssignmentEvent> out = new ArrayList<>();
        for (Document e : events.find(Filters.eq("falloutId", falloutId)).sort(Sorts.descending("occurredAt")).limit(50)) {
            Number rule = e.get("ruleId", Number.class);
            out.add(new AssignmentEvent(e.getString("fromTeam"), e.getString("toTeam"), e.getString("source"),
                    rule == null ? null : rule.longValue(), e.getString("reason"), e.getString("actor"),
                    instant(e.getDate("occurredAt"))));
        }
        return out;
    }

    // ---------------------------------------------------------------- helpers

    private Map<String, String> milestoneNames() {
        Map<String, String> out = new HashMap<>();
        milestones().forEach(m -> out.put(m.templateId(), m.milestoneName()));
        return out;
    }

    private Map<String, Long> countBy(Bson match, String field) {
        Map<String, Long> out = new HashMap<>();
        fallouts.aggregate(List.of(Aggregates.match(match), Aggregates.group(field, Accumulators.sum("n", 1))))
                .forEach(d -> out.put(d.getString("_id"), d.get("n", Number.class).longValue()));
        return out;
    }

    private static Team team(Document t, long open, long ruleCount) {
        return new Team(String.valueOf(t.get("_id")), t.getString("displayName") == null ? String.valueOf(t.get("_id"))
                : t.getString("displayName"), t.getString("description"), !Boolean.FALSE.equals(t.get("active")), open,
                ruleCount, t.getString("updatedBy"), instant(t.getDate("updatedAt")));
    }

    private static void put(Document d, String k, Object v) {
        if (v != null) {
            d.append(k, v);
        }
    }

    private static Instant instant(Date d) {
        return d == null ? null : d.toInstant();
    }
}
