package com.jeopardy.api.fallouts;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * PostgreSQL queries behind the fallout work queue. Excludes ADR-014 {@code COALESCED_TO_BPMN:<id>} rows:
 * those are the same incident as the Flowable fallout they were merged into.
 */
@Repository
public class FalloutWorkQueueRepository {

    static final String NOT_COALESCED = "COALESCE(f.resolution_action, '') NOT LIKE 'COALESCED_TO_BPMN:%'";

    /**
     * Latest row per fallout with its owning team resolved by {@code fallout_effective_team} (Flyway V4: manual move,
     * then routing rule, then the event's queue), joined to the entity's latest row.
     */
    private static final String BASE_CTE = """
            WITH f0 AS (
                SELECT DISTINCT ON (fallout_id)
                       fallout_id, created_at, entity_key, entity_level, milestone_id, template_id, error_code,
                       fallout_status, assigned_group, resolution_action, opened_at, resolved_at, mttr_ms,
                       details_jsonb, updated_at
                FROM entity_fallouts
                ORDER BY fallout_id, updated_at DESC
            ),
            f AS (
                SELECT f0.*,
                       fallout_effective_team(f0.fallout_id, f0.template_id, f0.error_code, f0.assigned_group) AS team,
                       fallout_assignment_source(f0.fallout_id, f0.template_id, f0.error_code, f0.assigned_group) AS team_source
                FROM f0
            ),
            e AS (
                SELECT DISTINCT ON (entity_key)
                       entity_key, order_type, item_type, status, customer_id, journey_role, anchor_order_id
                FROM tracked_entities
                WHERE entity_key IN (SELECT entity_key FROM f)
                ORDER BY entity_key, last_event_time DESC
            )
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public FalloutWorkQueueRepository(
            @Qualifier("postgresJdbc") NamedParameterJdbcTemplate jdbc,
            ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    public record Query(
            FalloutWorkQueueService.StatusGroup statusGroup,
            String queue,
            String errorCode,
            String journeyRole,
            String orderType,
            String search,
            boolean oldestFirst,
            int limit,
            int offset) {
    }

    public List<FalloutWorkQueueResponse.Item> findItems(Query q) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        String where = whereClause(q, params, true, true);
        params.addValue("limit", q.limit()).addValue("offset", q.offset());
        String order = q.oldestFirst() ? "f.opened_at ASC, f.fallout_id" : "f.opened_at DESC, f.fallout_id";
        String sql = BASE_CTE + """
                SELECT f.*, e.order_type, e.item_type, e.status AS entity_status, e.customer_id, e.journey_role,
                       e.anchor_order_id, m.display_name AS milestone_name,
                       inc.incident_id, inc.title AS incident_title, inc.severity AS incident_severity,
                       ft.display_name AS team_name
                FROM f
                LEFT JOIN e ON e.entity_key = f.entity_key
                LEFT JOIN fallout_teams ft ON ft.team_id = f.team
                LEFT JOIN LATERAL (
                    SELECT display_name FROM entity_milestones em
                    WHERE em.entity_key = f.entity_key AND em.milestone_id = f.milestone_id
                    ORDER BY em.updated_at DESC LIMIT 1
                ) m ON TRUE
                LEFT JOIN LATERAL (
                    SELECT incident_id, title, severity FROM ops_incidents oi
                    WHERE oi.status IN ('OPEN', 'ACKNOWLEDGED') AND oi.error_code = f.error_code
                      AND (oi.template_id = f.template_id OR oi.template_id = 'UNKNOWN')
                    ORDER BY oi.opened_at DESC LIMIT 1
                ) inc ON f.fallout_status IN ('OPEN', 'IN_QUEUE', 'RETRYING')
                """ + where + " ORDER BY " + order + " LIMIT :limit OFFSET :offset";
        return jdbc.query(sql, params, (rs, i) -> mapItem(rs));
    }

    public long count(Query q) {
        MapSqlParameterSource params = new MapSqlParameterSource();
        String sql = BASE_CTE + "SELECT COUNT(*) FROM f LEFT JOIN e ON e.entity_key = f.entity_key"
                + whereClause(q, params, true, true);
        Long n = jdbc.queryForObject(sql, params, Long.class);
        return n == null ? 0L : n;
    }

    /** Open-fallout counts per value of {@code column} ("assigned_group" or "error_code"), ignoring that filter. */
    public List<FalloutWorkQueueResponse.Facet> openFacet(Query q, String column) {
        if (!"assigned_group".equals(column) && !"error_code".equals(column)) {
            throw new IllegalArgumentException("Unsupported facet column " + column);
        }
        Query open = new Query(FalloutWorkQueueService.StatusGroup.OPEN,
                "assigned_group".equals(column) ? null : q.queue(),
                "error_code".equals(column) ? null : q.errorCode(),
                q.journeyRole(), q.orderType(), q.search(), q.oldestFirst(), q.limit(), q.offset());
        MapSqlParameterSource params = new MapSqlParameterSource();
        String value = "assigned_group".equals(column) ? "f.team" : "COALESCE(f.error_code, 'UNASSIGNED')";
        String sql = BASE_CTE + "SELECT " + value + " AS v, COUNT(*) AS n, MAX(ft.display_name) AS label "
                + "FROM f LEFT JOIN e ON e.entity_key = f.entity_key "
                + "LEFT JOIN fallout_teams ft ON ft.team_id = f.team AND " + ("assigned_group".equals(column) ? "TRUE" : "FALSE")
                + whereClause(open, params, true, true)
                + " GROUP BY 1 ORDER BY n DESC, v LIMIT 50";
        return jdbc.query(sql, params, (rs, i) -> new FalloutWorkQueueResponse.Facet(
                rs.getString("v"), rs.getString("label"), rs.getLong("n")));
    }

    /** Per-queue open load and MTTR of fallouts resolved since {@code since}. */
    public List<FalloutWorkQueueResponse.QueueStats> queueStats(Instant since) {
        MapSqlParameterSource params = new MapSqlParameterSource("since", Timestamp.from(since));
        String sql = BASE_CTE + """
                SELECT f.team AS q,
                       COUNT(*) FILTER (WHERE f.fallout_status IN ('OPEN', 'IN_QUEUE', 'RETRYING')) AS open_count,
                       MIN(f.opened_at) FILTER (WHERE f.fallout_status IN ('OPEN', 'IN_QUEUE', 'RETRYING')) AS oldest_open,
                       COUNT(*) FILTER (WHERE f.fallout_status = 'RESOLVED' AND f.resolved_at >= :since) AS resolved_count,
                       AVG(f.mttr_ms) FILTER (WHERE f.fallout_status = 'RESOLVED' AND f.resolved_at >= :since
                                               AND f.mttr_ms > 0) AS avg_mttr,
                       percentile_cont(0.9) WITHIN GROUP (ORDER BY f.mttr_ms)
                           FILTER (WHERE f.fallout_status = 'RESOLVED' AND f.resolved_at >= :since
                                   AND f.mttr_ms > 0) AS p90_mttr
                FROM f
                """ + " WHERE " + NOT_COALESCED + "\n" + """
                GROUP BY 1
                HAVING COUNT(*) FILTER (WHERE f.fallout_status IN ('OPEN', 'IN_QUEUE', 'RETRYING')) > 0
                    OR COUNT(*) FILTER (WHERE f.fallout_status = 'RESOLVED' AND f.resolved_at >= :since) > 0
                ORDER BY open_count DESC, q
                """;
        // Every active configured team gets a tile even with nothing open, so a new team is visible on day one.
        sql = "SELECT COALESCE(s.q, at.team_id) AS q,"
                + " COALESCE(at.display_name, (SELECT t.display_name FROM fallout_teams t WHERE t.team_id = s.q)) AS team_name,"
                + " COALESCE(s.open_count, 0) AS open_count, s.oldest_open, COALESCE(s.resolved_count, 0) AS resolved_count,"
                + " s.avg_mttr, s.p90_mttr"
                + " FROM (" + sql + ") s"
                + " FULL OUTER JOIN (SELECT team_id, display_name FROM fallout_teams WHERE active) at ON at.team_id = s.q"
                + " ORDER BY open_count DESC, q";
        return jdbc.query(sql, params, (rs, i) -> new FalloutWorkQueueResponse.QueueStats(
                rs.getString("q"),
                rs.getString("team_name"),
                rs.getLong("open_count"),
                instant(rs, "oldest_open"),
                rs.getLong("resolved_count"),
                nullableDouble(rs, "avg_mttr"),
                nullableDouble(rs, "p90_mttr")));
    }

    static String whereClause(Query q, MapSqlParameterSource params, boolean withStatus, boolean withFilters) {
        StringBuilder w = new StringBuilder(" WHERE ").append(NOT_COALESCED);
        if (withStatus) {
            switch (q.statusGroup()) {
                case OPEN -> w.append(" AND f.fallout_status IN ('OPEN', 'IN_QUEUE', 'RETRYING')");
                case RESOLVED -> w.append(" AND f.fallout_status IN ('RESOLVED', 'CANCELLED')");
                default -> { }
            }
        }
        if (withFilters) {
            if (q.queue() != null) {
                w.append(" AND f.team = :queue");
                params.addValue("queue", q.queue());
            }
            if (q.errorCode() != null) {
                w.append(" AND f.error_code = :errorCode");
                params.addValue("errorCode", q.errorCode());
            }
            if (q.journeyRole() != null) {
                w.append(" AND COALESCE(e.journey_role, 'CUSTOMER') = :journeyRole");
                params.addValue("journeyRole", q.journeyRole());
            }
            if (q.orderType() != null) {
                w.append(" AND e.order_type = :orderType");
                params.addValue("orderType", q.orderType());
            }
            if (q.search() != null) {
                w.append(" AND (f.entity_key ILIKE :search OR f.fallout_id ILIKE :search"
                        + " OR e.anchor_order_id ILIKE :search OR e.customer_id ILIKE :search"
                        + " OR f.error_code ILIKE :search)");
                params.addValue("search", "%" + q.search() + "%");
            }
        }
        return w.toString();
    }

    private FalloutWorkQueueResponse.Item mapItem(ResultSet rs) throws SQLException {
        Map<String, Object> d = parseJson(rs.getString("details_jsonb"));
        int occurrence = d.get("occurrenceCount") instanceof Number n ? n.intValue() : 1;
        boolean repeat = Boolean.TRUE.equals(d.get("isRepeatFallout")) || occurrence > 1;
        Long mttr = rs.getObject("mttr_ms") != null ? rs.getLong("mttr_ms") : null;
        return new FalloutWorkQueueResponse.Item(
                rs.getString("fallout_id"),
                rs.getString("entity_key"),
                rs.getString("entity_level"),
                rs.getString("order_type"),
                rs.getString("item_type"),
                rs.getString("entity_status"),
                rs.getString("journey_role"),
                rs.getString("anchor_order_id"),
                rs.getString("customer_id"),
                rs.getString("milestone_id"),
                rs.getString("milestone_name"),
                rs.getString("template_id"),
                rs.getString("error_code"),
                rs.getString("fallout_status"),
                rs.getString("team"),
                rs.getString("team_name"),
                rs.getString("team_source"),
                rs.getString("assigned_group"),
                rs.getString("resolution_action"),
                d.get("source") instanceof String s ? s : null,
                d.get("message") instanceof String s ? s : null,
                repeat,
                Math.max(1, occurrence),
                d.get("previousFalloutId") instanceof String s ? s : null,
                instant(rs, "opened_at"),
                instant(rs, "resolved_at"),
                mttr,
                instant(rs, "updated_at"),
                rs.getString("incident_id"),
                rs.getString("incident_title"),
                rs.getString("incident_severity"));
    }

    private Map<String, Object> parseJson(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() { });
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private static Instant instant(ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    private static Double nullableDouble(ResultSet rs, String col) throws SQLException {
        double v = rs.getDouble(col);
        return rs.wasNull() ? null : v;
    }
}
