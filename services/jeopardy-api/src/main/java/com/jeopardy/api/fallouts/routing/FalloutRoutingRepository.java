package com.jeopardy.api.fallouts.routing;

import com.jeopardy.api.fallouts.routing.FalloutRoutingDtos.AssignmentEvent;
import com.jeopardy.api.fallouts.routing.FalloutRoutingDtos.Milestone;
import com.jeopardy.api.fallouts.routing.FalloutRoutingDtos.Rule;
import com.jeopardy.api.fallouts.routing.FalloutRoutingDtos.Team;
import com.jeopardy.api.fallouts.routing.FalloutRoutingDtos.UncoveredMilestone;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * PostgreSQL access for fallout routing. Ownership itself is resolved by the SQL function
 * {@code fallout_effective_team(...)} (Flyway V4) so every reader shares one definition.
 */
@Repository
public class FalloutRoutingRepository {

    /** Serialises routing changes so freeze -> change -> diff is never interleaved with another change. */
    private static final long ROUTING_LOCK_KEY = 7_301_001L;

    static final String OPEN_STATUSES = "('OPEN', 'IN_QUEUE', 'RETRYING')";
    static final String CLOSED_STATUSES = "('RESOLVED', 'CANCELLED')";
    static final String NOT_COALESCED = "COALESCE(resolution_action, '') NOT LIKE 'COALESCED_TO_BPMN:%'";

    /** Latest row per fallout. */
    private static final String LATEST = """
            SELECT DISTINCT ON (fallout_id) fallout_id, template_id, error_code, assigned_group,
                   fallout_status, resolution_action
            FROM entity_fallouts
            ORDER BY fallout_id, updated_at DESC
            """;

    private static final String EFFECTIVE = "fallout_effective_team(l.fallout_id, l.template_id, l.error_code, l.assigned_group)";

    private static final String MILESTONE_NAME = """
            (SELECT mt.default_display_name FROM config_milestone_templates mt
              WHERE mt.template_id = %s ORDER BY mt.version DESC LIMIT 1)
            """;

    private final NamedParameterJdbcTemplate jdbc;

    public FalloutRoutingRepository(@Qualifier("postgresJdbc") NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public record CurrentFallout(
            String falloutId, String status, String templateId, String errorCode, String eventQueue,
            String team, String source) {

        public boolean open() {
            return "OPEN".equals(status) || "IN_QUEUE".equals(status) || "RETRYING".equals(status);
        }
    }

    public void lockRouting() {
        jdbc.query("SELECT pg_advisory_xact_lock(:k)", new MapSqlParameterSource("k", ROUTING_LOCK_KEY), rs -> null);
    }

    // ---------------------------------------------------------------- teams

    public List<Team> listTeams() {
        String sql = "WITH l AS (" + LATEST + "), "
                + "open_owner AS (SELECT " + EFFECTIVE + " AS team FROM l WHERE l.fallout_status IN " + OPEN_STATUSES
                + " AND " + NOT_COALESCED.replace("resolution_action", "l.resolution_action") + ") "
                + """
                SELECT t.team_id, t.display_name, t.description, t.active, t.updated_by, t.updated_at,
                       (SELECT COUNT(*) FROM open_owner o WHERE o.team = t.team_id) AS open_count,
                       (SELECT COUNT(*) FROM fallout_routing_rules r WHERE r.team_id = t.team_id) AS rule_count
                FROM fallout_teams t
                ORDER BY t.active DESC, t.display_name
                """;
        return jdbc.query(sql, new MapSqlParameterSource(), (rs, i) -> new Team(
                rs.getString("team_id"), rs.getString("display_name"), rs.getString("description"),
                rs.getBoolean("active"), rs.getLong("open_count"), rs.getLong("rule_count"),
                rs.getString("updated_by"), instant(rs, "updated_at")));
    }

    public Optional<Team> findTeam(String teamId) {
        return listTeams().stream().filter(t -> t.teamId().equals(teamId)).findFirst();
    }

    public boolean teamExists(String teamId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM fallout_teams WHERE team_id = :id",
                new MapSqlParameterSource("id", teamId), Long.class);
        return n != null && n > 0;
    }

    public boolean teamActive(String teamId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM fallout_teams WHERE team_id = :id AND active",
                new MapSqlParameterSource("id", teamId), Long.class);
        return n != null && n > 0;
    }

    public void insertTeam(String teamId, String displayName, String description, boolean active, String actor) {
        jdbc.update("""
                INSERT INTO fallout_teams (team_id, display_name, description, active, created_by, updated_by)
                VALUES (:id, :name, :description, :active, :actor, :actor)
                """, new MapSqlParameterSource("id", teamId).addValue("name", displayName)
                .addValue("description", description).addValue("active", active).addValue("actor", actor));
    }

    public void updateTeam(String teamId, String displayName, String description, boolean active, String actor) {
        jdbc.update("""
                UPDATE fallout_teams SET display_name = :name, description = :description, active = :active,
                       updated_by = :actor, updated_at = NOW()
                WHERE team_id = :id
                """, new MapSqlParameterSource("id", teamId).addValue("name", displayName)
                .addValue("description", description).addValue("active", active).addValue("actor", actor));
    }

    public long countRulesForTeam(String teamId) {
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM fallout_routing_rules WHERE team_id = :id",
                new MapSqlParameterSource("id", teamId), Long.class);
        return n == null ? 0 : n;
    }

    public Map<String, String> teamNames() {
        Map<String, String> names = new HashMap<>();
        jdbc.query("SELECT team_id, display_name FROM fallout_teams", rs -> {
            names.put(rs.getString(1), rs.getString(2));
        });
        return names;
    }

    // ---------------------------------------------------------------- rules

    public List<Rule> listRules() {
        String sql = "WITH l AS (" + LATEST + "), "
                + "open_unpinned AS (SELECT l.* FROM l WHERE l.fallout_status IN " + OPEN_STATUSES
                + " AND " + NOT_COALESCED.replace("resolution_action", "l.resolution_action")
                + " AND NOT EXISTS (SELECT 1 FROM fallout_assignments a WHERE a.fallout_id = l.fallout_id)), "
                + """
                winning AS (
                    SELECT w.rule_id, COUNT(*) AS n
                    FROM open_unpinned o
                    JOIN LATERAL (
                        SELECT r.rule_id FROM fallout_routing_rules r
                        WHERE r.template_id = o.template_id AND (r.error_code = o.error_code OR r.error_code IS NULL)
                        ORDER BY (r.error_code IS NULL), r.rule_id LIMIT 1
                    ) w ON TRUE
                    GROUP BY w.rule_id
                )
                SELECT r.rule_id, r.template_id, r.error_code, r.team_id, t.display_name AS team_name,
                       r.updated_by, r.updated_at, COALESCE(w.n, 0) AS open_count,
                """ + MILESTONE_NAME.formatted("r.template_id") + """
                       AS milestone_name
                FROM fallout_routing_rules r
                JOIN fallout_teams t ON t.team_id = r.team_id
                LEFT JOIN winning w ON w.rule_id = r.rule_id
                ORDER BY milestone_name NULLS LAST, r.template_id, r.error_code NULLS FIRST
                """;
        return jdbc.query(sql, new MapSqlParameterSource(), (rs, i) -> mapRule(rs));
    }

    public Optional<Rule> findRule(long ruleId) {
        return listRules().stream().filter(r -> r.ruleId() == ruleId).findFirst();
    }

    public Optional<Long> findRuleId(String templateId, String errorCode) {
        List<Long> ids = jdbc.query("""
                SELECT rule_id FROM fallout_routing_rules
                WHERE template_id = :t AND COALESCE(error_code, '') = COALESCE(:e, '')
                """, new MapSqlParameterSource("t", templateId).addValue("e", errorCode), (rs, i) -> rs.getLong(1));
        return ids.stream().findFirst();
    }

    public long insertRule(String templateId, String errorCode, String teamId, String actor) {
        Long id = jdbc.queryForObject("""
                INSERT INTO fallout_routing_rules (template_id, error_code, team_id, created_by, updated_by)
                VALUES (:t, :e, :team, :actor, :actor) RETURNING rule_id
                """, new MapSqlParameterSource("t", templateId).addValue("e", errorCode)
                .addValue("team", teamId).addValue("actor", actor), Long.class);
        return id == null ? -1 : id;
    }

    public void updateRule(long ruleId, String templateId, String errorCode, String teamId, String actor) {
        jdbc.update("""
                UPDATE fallout_routing_rules SET template_id = :t, error_code = :e, team_id = :team,
                       updated_by = :actor, updated_at = NOW()
                WHERE rule_id = :id
                """, new MapSqlParameterSource("id", ruleId).addValue("t", templateId).addValue("e", errorCode)
                .addValue("team", teamId).addValue("actor", actor));
    }

    public void deleteRule(long ruleId) {
        jdbc.update("DELETE FROM fallout_routing_rules WHERE rule_id = :id", new MapSqlParameterSource("id", ruleId));
    }

    public Optional<String> ruleTemplate(long ruleId) {
        List<String> t = jdbc.query("SELECT template_id FROM fallout_routing_rules WHERE rule_id = :id",
                new MapSqlParameterSource("id", ruleId), (rs, i) -> rs.getString(1));
        return t.stream().findFirst();
    }

    // ---------------------------------------------------------------- coverage + pickers

    public List<UncoveredMilestone> uncovered() {
        String sql = "WITH l AS (" + LATEST + ") "
                + "SELECT l.template_id, COUNT(*) AS n, "
                + "ARRAY_AGG(DISTINCT COALESCE(NULLIF(BTRIM(l.assigned_group), ''), 'UNASSIGNED')) AS queues, "
                + MILESTONE_NAME.formatted("l.template_id") + " AS milestone_name "
                + "FROM l WHERE l.fallout_status IN " + OPEN_STATUSES
                + " AND " + NOT_COALESCED.replace("resolution_action", "l.resolution_action")
                + " AND l.template_id IS NOT NULL"
                + " AND NOT EXISTS (SELECT 1 FROM fallout_assignments a WHERE a.fallout_id = l.fallout_id)"
                + " AND NOT EXISTS (SELECT 1 FROM fallout_routing_rules r WHERE r.template_id = l.template_id"
                + "                 AND (r.error_code = l.error_code OR r.error_code IS NULL))"
                + " GROUP BY l.template_id ORDER BY n DESC, l.template_id";
        return jdbc.query(sql, new MapSqlParameterSource(), (rs, i) -> new UncoveredMilestone(
                rs.getString("template_id"), rs.getString("milestone_name"), rs.getLong("n"), strings(rs.getArray("queues"))));
    }

    /** Configured milestone templates plus any template seen on a fallout (so legacy ids stay routable). */
    public List<Milestone> milestones() {
        // Journey step names come from active blueprints (config), not from scanning event tables.
        String sql = """
                WITH steps AS (
                    SELECT s ->> 'useTemplate' AS template_id,
                           ARRAY_AGG(DISTINCT s ->> 'displayName') FILTER (WHERE s ->> 'displayName' IS NOT NULL) AS names
                    FROM config_journey_blueprints b,
                         jsonb_path_query(b.definition_jsonb, 'strict $.** ? (exists(@.useTemplate))') s
                    WHERE b.is_active
                    GROUP BY 1
                )
                SELECT ids.template_id, %s AS milestone_name, steps.names
                FROM (
                    SELECT template_id FROM config_milestone_templates
                    UNION
                    SELECT DISTINCT template_id FROM entity_fallouts WHERE template_id IS NOT NULL
                ) ids
                LEFT JOIN steps ON steps.template_id = ids.template_id
                ORDER BY milestone_name NULLS LAST, ids.template_id
                """.formatted(MILESTONE_NAME.formatted("ids.template_id"));
        return jdbc.query(sql, new MapSqlParameterSource(), (rs, i) -> new Milestone(
                rs.getString(1), rs.getString(2), strings(rs.getArray(3))));
    }

    public boolean milestoneKnown(String templateId) {
        Long n = jdbc.queryForObject("""
                SELECT (SELECT COUNT(*) FROM config_milestone_templates WHERE template_id = :t)
                     + (SELECT COUNT(*) FROM (SELECT 1 FROM entity_fallouts WHERE template_id = :t LIMIT 1) x)
                """, new MapSqlParameterSource("t", templateId), Long.class);
        return n != null && n > 0;
    }

    public List<String> knownErrorCodes() {
        return jdbc.query("""
                SELECT error_code FROM entity_fallouts WHERE error_code IS NOT NULL AND error_code <> ''
                GROUP BY error_code ORDER BY COUNT(*) DESC, error_code LIMIT 200
                """, new MapSqlParameterSource(), (rs, i) -> rs.getString(1));
    }

    // ---------------------------------------------------------------- freeze / diff / audit

    /**
     * Pins the current owner of every resolved fallout on these milestones that is not pinned yet, so a rule
     * change cannot rewrite history. Must run BEFORE the rule change, inside the same transaction.
     */
    public int freezeResolved(Collection<String> templateIds, String actor) {
        if (templateIds.isEmpty()) {
            return 0;
        }
        String sql = "WITH l AS (" + LATEST.replace("FROM entity_fallouts",
                "FROM entity_fallouts WHERE fallout_id IN (SELECT fallout_id FROM entity_fallouts WHERE template_id IN (:t))") + ") "
                + "INSERT INTO fallout_assignments (fallout_id, team_id, source, reason, assigned_by) "
                + "SELECT l.fallout_id, " + EFFECTIVE + ", 'FROZEN', 'Owner at resolution, kept when routing changed', :actor "
                + "FROM l WHERE l.template_id IN (:t) AND l.fallout_status IN " + CLOSED_STATUSES + " "
                + "ON CONFLICT (fallout_id) DO NOTHING";
        return jdbc.update(sql, new MapSqlParameterSource("t", templateIds).addValue("actor", actor));
    }

    /** Current owner of each open (non-coalesced) fallout on these milestones. */
    public Map<String, String> openOwners(Collection<String> templateIds) {
        Map<String, String> owners = new HashMap<>();
        if (templateIds.isEmpty()) {
            return owners;
        }
        String sql = "WITH l AS (" + LATEST.replace("FROM entity_fallouts",
                "FROM entity_fallouts WHERE fallout_id IN (SELECT fallout_id FROM entity_fallouts WHERE template_id IN (:t))") + ") "
                + "SELECT l.fallout_id, " + EFFECTIVE + " AS team FROM l "
                + "WHERE l.template_id IN (:t) AND l.fallout_status IN " + OPEN_STATUSES
                + " AND " + NOT_COALESCED.replace("resolution_action", "l.resolution_action");
        jdbc.query(sql, new MapSqlParameterSource("t", templateIds), rs -> {
            owners.put(rs.getString("fallout_id"), rs.getString("team"));
        });
        return owners;
    }

    public void insertEvent(String falloutId, String fromTeam, String toTeam, String source, Long ruleId,
                            String reason, String actor) {
        jdbc.update("""
                INSERT INTO fallout_assignment_events (fallout_id, from_team, to_team, source, rule_id, reason, actor)
                VALUES (:f, :from, :to, :source, :rule, :reason, :actor)
                """, new MapSqlParameterSource("f", falloutId).addValue("from", fromTeam).addValue("to", toTeam)
                .addValue("source", source).addValue("rule", ruleId).addValue("reason", reason).addValue("actor", actor));
    }

    // ---------------------------------------------------------------- single fallout

    public Optional<CurrentFallout> currentFallout(String falloutId) {
        String sql = """
                SELECT l.fallout_id, l.fallout_status, l.template_id, l.error_code, l.assigned_group,
                       fallout_effective_team(l.fallout_id, l.template_id, l.error_code, l.assigned_group) AS team,
                       fallout_assignment_source(l.fallout_id, l.template_id, l.error_code, l.assigned_group) AS source
                FROM (
                    SELECT fallout_id, fallout_status, template_id, error_code, assigned_group
                    FROM entity_fallouts WHERE fallout_id = :f ORDER BY updated_at DESC LIMIT 1
                ) l
                """;
        List<CurrentFallout> rows = jdbc.query(sql, new MapSqlParameterSource("f", falloutId), (rs, i) -> new CurrentFallout(
                rs.getString("fallout_id"), rs.getString("fallout_status"), rs.getString("template_id"),
                rs.getString("error_code"), rs.getString("assigned_group"), rs.getString("team"), rs.getString("source")));
        return rows.stream().findFirst();
    }

    public void upsertManual(String falloutId, String teamId, String reason, String actor) {
        jdbc.update("""
                INSERT INTO fallout_assignments (fallout_id, team_id, source, reason, assigned_by, assigned_at)
                VALUES (:f, :team, 'MANUAL', :reason, :actor, NOW())
                ON CONFLICT (fallout_id) DO UPDATE SET team_id = EXCLUDED.team_id, source = 'MANUAL',
                    reason = EXCLUDED.reason, assigned_by = EXCLUDED.assigned_by, assigned_at = EXCLUDED.assigned_at,
                    rule_id = NULL
                """, new MapSqlParameterSource("f", falloutId).addValue("team", teamId)
                .addValue("reason", reason).addValue("actor", actor));
    }

    public int deleteManual(String falloutId) {
        return jdbc.update("DELETE FROM fallout_assignments WHERE fallout_id = :f AND source = 'MANUAL'",
                new MapSqlParameterSource("f", falloutId));
    }

    public List<AssignmentEvent> history(String falloutId) {
        return jdbc.query("""
                SELECT from_team, to_team, source, rule_id, reason, actor, occurred_at
                FROM fallout_assignment_events WHERE fallout_id = :f ORDER BY occurred_at DESC, event_id DESC LIMIT 50
                """, new MapSqlParameterSource("f", falloutId), (rs, i) -> new AssignmentEvent(
                rs.getString("from_team"), rs.getString("to_team"), rs.getString("source"),
                rs.getObject("rule_id") == null ? null : rs.getLong("rule_id"),
                rs.getString("reason"), rs.getString("actor"), instant(rs, "occurred_at")));
    }

    // ---------------------------------------------------------------- mapping

    private static Rule mapRule(ResultSet rs) throws SQLException {
        return new Rule(rs.getLong("rule_id"), rs.getString("template_id"), rs.getString("milestone_name"),
                rs.getString("error_code"), rs.getString("team_id"), rs.getString("team_name"),
                rs.getLong("open_count"), rs.getString("updated_by"), instant(rs, "updated_at"));
    }

    private static List<String> strings(Array array) throws SQLException {
        if (array == null) {
            return List.of();
        }
        Object[] values = (Object[]) array.getArray();
        return Arrays.stream(values).map(String::valueOf).toList();
    }

    private static Instant instant(ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }
}
