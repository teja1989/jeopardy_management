package com.jeopardy.engine.store.analytics;

import com.jeopardy.engine.core.model.EntityMutation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class AnalyticsRowsTest {

    /** Columns of a ClickHouse table in db/clickhouse/init.sql, including columns added later with ALTER. */
    static Set<String> columns(String table) throws Exception {
        String sql = Files.readString(Path.of("../../../db/clickhouse/init.sql"));
        Set<String> cols = new LinkedHashSet<>();
        Matcher create = Pattern.compile("CREATE TABLE IF NOT EXISTS jeopardy\\." + table + "\\s*\\((.*?)\\)\\s*ENGINE", Pattern.DOTALL).matcher(sql);
        assertThat(create.find()).as(table).isTrue();
        for (String line : create.group(1).split("\n")) {
            Matcher c = Pattern.compile("^\\s*([a-z_]+)\\s+[A-Z]").matcher(line);
            if (c.find() && !line.trim().startsWith("INDEX")) {
                cols.add(c.group(1));
            }
        }
        Matcher alter = Pattern.compile("ALTER TABLE jeopardy\\." + table + "\\s+ADD COLUMN IF NOT EXISTS ([a-z_]+)").matcher(sql);
        while (alter.find()) {
            cols.add(alter.group(1));
        }
        return cols;
    }

    @Test
    @DisplayName("005/FR-062 analytics rows carry exactly the columns of milestone_telemetry and fallout_events")
    void rowsMatchTables() throws Exception {
        EntityMutation m = new EntityMutation();
        m.setEntityKey("ORD-1:ITM-1");
        m.setMilestoneId("S2");
        m.setMilestoneStatus("BREACHED");
        m.setEmitTelemetry(true);
        m.setHasFalloutUpdate(true);
        m.setFalloutId("FLT-1");
        m.setAssignedQueue("ADAPTER_QUEUE");
        m.setLastEventTimeMs(1_800_000_000_000L);

        Map<String, Object> ms = AnalyticsRows.milestone(m, 0);
        assertThat(ms.keySet()).containsExactlyInAnyOrderElementsOf(columns("milestone_telemetry"));
        assertThat(ms.get("is_breached")).isEqualTo(1);
        assertThat(ms.get("event_time")).isEqualTo("2027-01-15 08:00:00.000");

        Map<String, Object> fo = AnalyticsRows.fallout(m, "PAYMENTS_L3", 0);
        assertThat(fo.keySet()).containsExactlyInAnyOrderElementsOf(columns("fallout_events"));
        assertThat(fo.get("assigned_queue")).as("the routed team wins over the adapter's queue").isEqualTo("PAYMENTS_L3");
        assertThat(AnalyticsRows.fallout(m, null, 0).get("assigned_queue")).isEqualTo("ADAPTER_QUEUE");

        m.setEmitTelemetry(false);
        m.setHasFalloutUpdate(false);
        assertThat(AnalyticsRows.milestone(m, 0)).isNull();
        assertThat(AnalyticsRows.fallout(m, null, 0)).isNull();
    }
}
