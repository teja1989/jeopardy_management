package com.jeopardy.engine.store.analytics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AnalyticsCorrectionTest {

    @Test
    @DisplayName("006/FR-007 a replayed journey's rows are deleted by entity key and every hourly figure is recomputed with the views' own query")
    void replaceAndRecompute() {
        List<String> del = AnalyticsCorrection.deletes("jeopardy", List.of("ORD-1", "ORD-1:L1"));
        assertThat(del).hasSize(2);
        assertThat(del.get(0)).startsWith("ALTER TABLE jeopardy.milestone_telemetry DELETE WHERE entity_key IN ('ORD-1','ORD-1:L1')");
        List<String> hour = AnalyticsCorrection.recomputeHour("jeopardy", "2026-11-18 10:00:00");
        assertThat(hour).hasSize(6);
        assertThat(String.join("\n", hour)).contains("exec_summary_hourly_agg_v2", "devops_bottlenecks_5m_agg", "fallout_queue_hourly_agg")
                .contains("toStartOfHour(event_time) = toDateTime('2026-11-18 10:00:00')");
        assertThat(AnalyticsCorrection.hourOf(1_763_460_123_000L)).isEqualTo("2025-11-18 10:00:00");
    }

    @Test
    @DisplayName("006/FR-007 entity keys from source systems cannot break out of the SQL; an hour must be an hour")
    void sqlIsSafe() {
        String sql = AnalyticsCorrection.deletes("jeopardy", List.of("X') OR 1=1 --", "a\\b")).get(0);
        assertThat(sql).contains("'X\\') OR 1=1 --'").contains("'a\\\\b'");
        assertThatThrownBy(() -> AnalyticsCorrection.recomputeHour("jeopardy", "2026-11-18 10:00:00'); DROP TABLE x; --"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AnalyticsCorrection.deletes("jeopardy", List.of())).isInstanceOf(IllegalArgumentException.class);
    }
}
