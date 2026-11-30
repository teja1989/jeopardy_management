package com.jeopardy.engine.store.analytics;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

/**
 * SQL that replaces a replayed journey's ClickHouse rows and recomputes the hourly figures built from them
 * (spec 006, FR-007). The recompute statements are the materialized views' own SELECTs, limited to one hour, so a
 * recomputed hour equals what the views would hold had the rebuilt rows been the original ones.
 */
public final class AnalyticsCorrection {

    private static final DateTimeFormatter HOUR = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:00:00").withZone(ZoneOffset.UTC);

    private AnalyticsCorrection() {
    }

    /** ClickHouse string literal: quotes and backslashes escaped, so entity keys can never break out of the SQL. */
    static String lit(String s) {
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }

    static String keys(Collection<String> entityKeys) {
        if (entityKeys.isEmpty()) {
            throw new IllegalArgumentException("no entity keys");
        }
        return entityKeys.stream().map(AnalyticsCorrection::lit).collect(Collectors.joining(","));
    }

    public static String hourOf(long epochMs) {
        return HOUR.format(Instant.ofEpochMilli(epochMs).truncatedTo(ChronoUnit.HOURS));
    }

    /** The hours holding the entities' current rows (TSV: one hour per line). */
    public static String hoursQuery(String db, Collection<String> entityKeys) {
        String in = keys(entityKeys);
        return "SELECT DISTINCT formatDateTime(toStartOfHour(event_time), '%Y-%m-%d %H:00:00') FROM " + db + ".milestone_telemetry"
                + " WHERE entity_key IN (" + in + ") UNION DISTINCT SELECT formatDateTime(toStartOfHour(event_time), '%Y-%m-%d %H:00:00')"
                + " FROM " + db + ".fallout_events WHERE entity_key IN (" + in + ")";
    }

    public static List<String> deletes(String db, Collection<String> entityKeys) {
        String in = keys(entityKeys);
        return List.of(
                "ALTER TABLE " + db + ".milestone_telemetry DELETE WHERE entity_key IN (" + in + ") SETTINGS mutations_sync = 2",
                "ALTER TABLE " + db + ".fallout_events DELETE WHERE entity_key IN (" + in + ") SETTINGS mutations_sync = 2");
    }

    /** Recomputes one hour ('yyyy-MM-dd HH:00:00') of every hourly figure from the base tables. */
    public static List<String> recomputeHour(String db, String hour) {
        if (!hour.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:00:00")) {
            throw new IllegalArgumentException("not an hour: " + hour);
        }
        String h = "toDateTime('" + hour + "')";
        List<String> out = new ArrayList<>();
        out.add("ALTER TABLE " + db + ".exec_summary_hourly_agg_v2 DELETE WHERE hour = " + h + " SETTINGS mutations_sync = 2");
        out.add("INSERT INTO " + db + ".exec_summary_hourly_agg_v2 SELECT toStartOfHour(event_time) AS hour, journey_role, order_family,"
                + " order_type, account_type, channel, countState() AS event_count, sumState(is_completed) AS completed_count,"
                + " sumState(is_breached) AS breached_count, sumState(has_fallout) AS fallout_count,"
                + " quantileState(0.50)(duration_ms) AS p50_duration_ms, quantileState(0.90)(duration_ms) AS p90_duration_ms"
                + " FROM " + db + ".milestone_telemetry WHERE toStartOfHour(event_time) = " + h
                + " GROUP BY hour, journey_role, order_family, order_type, account_type, channel");
        out.add("ALTER TABLE " + db + ".devops_bottlenecks_5m_agg DELETE WHERE bucket_5m >= " + h + " AND bucket_5m < " + h
                + " + INTERVAL 1 HOUR SETTINGS mutations_sync = 2");
        out.add("INSERT INTO " + db + ".devops_bottlenecks_5m_agg SELECT toStartOfFiveMinutes(event_time) AS bucket_5m, domain, template_id,"
                + " error_code, order_type, countState() AS event_count, sumState(is_breached) AS breached_count,"
                + " avgState(retry_count) AS avg_retry_count, quantileState(0.90)(duration_ms) AS p90_duration_ms,"
                + " uniqState(entity_key) AS unique_entities FROM " + db + ".milestone_telemetry WHERE toStartOfHour(event_time) = " + h
                + " GROUP BY bucket_5m, domain, template_id, error_code, order_type");
        out.add("ALTER TABLE " + db + ".fallout_queue_hourly_agg DELETE WHERE hour = " + h + " SETTINGS mutations_sync = 2");
        out.add("INSERT INTO " + db + ".fallout_queue_hourly_agg SELECT toStartOfHour(event_time) AS hour, assigned_queue, error_code,"
                + " order_type, account_type, countState() AS event_count, avgStateIf(mttr_ms, mttr_ms > 0) AS avg_mttr_ms,"
                + " quantileStateIf(0.90)(mttr_ms, mttr_ms > 0) AS p90_mttr_ms FROM " + db + ".fallout_events"
                + " WHERE toStartOfHour(event_time) = " + h + " GROUP BY hour, assigned_queue, error_code, order_type, account_type");
        return out;
    }
}
