package com.jeopardy.engine.store.engine;

import com.mongodb.client.MongoDatabase;
import org.bson.Document;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * A snapshot of {@code routing_rules} and {@code teams} (spec 004, FR-021). Both collections are owned by the console
 * (spec 005); the engine only reads them. A rule counts only when its team exists and is not inactive.
 */
public final class RoutingTable {

    public static final String RULES = "routing_rules";
    public static final String TEAMS = "teams";
    public static final String WILDCARD = "*";

    /** How a team was chosen, stored on the fallout as {@code routedBy}. */
    public enum RoutedBy { RULE, TEMPLATE_RULE, ASSIGNED_QUEUE, DEFAULT }

    public record Route(String team, RoutedBy routedBy) {
    }

    private final Map<String, String> rules;
    private final Set<String> activeTeams;
    private final String defaultTeam;

    public RoutingTable(Map<String, String> rules, Set<String> activeTeams, String defaultTeam) {
        this.rules = Map.copyOf(rules);
        this.activeTeams = Set.copyOf(activeTeams);
        this.defaultTeam = defaultTeam;
    }

    public static RoutingTable empty(String defaultTeam) {
        return new RoutingTable(Map.of(), Set.of(), defaultTeam);
    }

    /** Reads both collections. Rules with {@code active: false} are skipped. */
    public static RoutingTable load(MongoDatabase db, String defaultTeam) {
        Set<String> teams = new HashSet<>();
        for (Document t : db.getCollection(TEAMS).find()) {
            if (!Boolean.FALSE.equals(t.get("active"))) {
                teams.add(String.valueOf(t.get("_id")));
            }
        }
        Map<String, String> rules = new HashMap<>();
        for (Document r : db.getCollection(RULES).find()) {
            if (Boolean.FALSE.equals(r.get("active")) || r.getString("templateId") == null || r.getString("teamId") == null) {
                continue;
            }
            String code = r.getString("errorCode") == null ? WILDCARD : r.getString("errorCode");
            rules.put(key(r.getString("templateId"), code), r.getString("teamId"));
        }
        return new RoutingTable(rules, teams, defaultTeam);
    }

    /** Order of FR-021: exact rule, template rule ({@code *}), the adapter's queue, the default team. */
    public Route route(String templateId, String errorCode, String assignedQueue) {
        if (templateId != null) {
            String exact = errorCode == null ? null : rules.get(key(templateId, errorCode));
            if (exact != null && activeTeams.contains(exact)) {
                return new Route(exact, RoutedBy.RULE);
            }
            String any = rules.get(key(templateId, WILDCARD));
            if (any != null && activeTeams.contains(any)) {
                return new Route(any, RoutedBy.TEMPLATE_RULE);
            }
        }
        if (assignedQueue != null && !assignedQueue.isBlank()) {
            return new Route(assignedQueue, RoutedBy.ASSIGNED_QUEUE);
        }
        return new Route(defaultTeam, RoutedBy.DEFAULT);
    }

    public int ruleCount() {
        return rules.size();
    }

    private static String key(String templateId, String errorCode) {
        return templateId + "\u0000" + errorCode;
    }
}
