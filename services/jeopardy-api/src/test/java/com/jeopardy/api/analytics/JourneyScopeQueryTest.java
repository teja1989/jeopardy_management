package com.jeopardy.api.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** Customer orders vs companion workload split (ADR-013) at the query level. */
class JourneyScopeQueryTest {

    private final AnalyticsQueryBuilder builder = new AnalyticsQueryBuilder();

    @Test
    void liveCountsFilterByJourneyRoleUnlessAll() {
        var customer = builder.buildPostgresLiveOpenQuery(null, null, null, null, null, null, null, null, null,
                Map.of(), JourneyScope.CUSTOMER);
        assertThat(customer.sql()).contains("AND journey_role = :journeyRole");
        assertThat(customer.params().getValue("journeyRole")).isEqualTo("CUSTOMER");

        var companion = builder.buildPostgresLiveOpenQuery(null, null, null, null, null, null, null, null, null,
                Map.of(), JourneyScope.COMPANION);
        assertThat(companion.params().getValue("journeyRole")).isEqualTo("COMPANION");

        var all = builder.buildPostgresLiveOpenQuery(null, null, null, null, null, null, null, null, null,
                Map.of(), JourneyScope.ALL);
        assertThat(all.sql()).doesNotContain("journey_role");
    }

    @Test
    void historicalSlicesAndTrendUseRoleAwareRollupAndFilter() {
        var slices = builder.buildClickHouseExecSlicesQuery(24, null, null, null, null, null, null, null, null,
                Map.of(), JourneyScope.CUSTOMER);
        assertThat(slices.sql()).contains("FROM jeopardy.exec_summary_hourly_agg_v2");
        assertThat(slices.sql()).contains("AND journey_role = :journeyRole");
        assertThat(slices.querySource()).isEqualTo("CH_MV_EXEC_SUMMARY_HOURLY");

        var trend = builder.buildClickHouseExecTrendQuery(24, null, null, null, null, null, null, null, null,
                Map.of(), JourneyScope.COMPANION);
        assertThat(trend.sql()).contains("FROM jeopardy.exec_summary_hourly_agg_v2");
        assertThat(trend.params().getValue("journeyRole")).isEqualTo("COMPANION");
    }

    @Test
    void rawTelemetryPathAlsoFiltersByJourneyRole() {
        var slices = builder.buildClickHouseExecSlicesQuery(24, null, null, null, null, "HANDSET", null, null, null,
                Map.of(), JourneyScope.CUSTOMER);
        assertThat(slices.sql()).contains("FROM jeopardy.milestone_telemetry");
        assertThat(slices.sql()).contains("AND journey_role = :journeyRole");
    }

    @Test
    void legacyOverloadsKeepUnfilteredBehaviour() {
        var legacy = builder.buildPostgresLiveOpenQuery(null, null, null, null, null, null, null, null, null, Map.of());
        assertThat(legacy.sql()).doesNotContain("journey_role");
    }

    @Test
    void scopeParsingIsStrict() {
        assertThat(JourneyScope.parse(null, JourneyScope.CUSTOMER)).isEqualTo(JourneyScope.CUSTOMER);
        assertThat(JourneyScope.parse("companion", JourneyScope.CUSTOMER)).isEqualTo(JourneyScope.COMPANION);
        assertThatThrownBy(() -> JourneyScope.parse("orders", JourneyScope.CUSTOMER))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
