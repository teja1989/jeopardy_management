package com.jeopardy.api.analytics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.jeopardy.api.common.ClickHouseCircuitBreaker;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

class SliceExplorerServiceTest {

    private SliceExplorerService service;

    @BeforeEach
    void setUp() {
        NamedParameterJdbcTemplate pg = mock(NamedParameterJdbcTemplate.class);
        NamedParameterJdbcTemplate ch = mock(NamedParameterJdbcTemplate.class);
        service = new SliceExplorerService(pg, ch, new AnalyticsQueryBuilder());
    }

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.shutdownExecutor();
        }
    }

    @Test
    void validatesSafeNativeAndDynamicSliceDimensions() {
        assertThat(service.normalizeAndValidateGroupBy(null)).isEqualTo("order_type");
        assertThat(service.normalizeAndValidateGroupBy("item_type")).isEqualTo("item_type");
        assertThat(service.normalizeAndValidateGroupBy("CHANNEL")).isEqualTo("channel");
        assertThat(service.normalizeAndValidateGroupBy("region")).isEqualTo("region");
        assertThat(service.normalizeAndValidateGroupBy("account_type")).isEqualTo("account_type");
        assertThat(service.normalizeAndValidateGroupBy("status")).isEqualTo("status");
        assertThat(service.normalizeAndValidateGroupBy("dim:donor_carrier")).isEqualTo("dim:donor_carrier");
    }

    @Test
    void rejectsSqlInjectionInGroupByParameter() {
        assertThatThrownBy(() -> service.normalizeAndValidateGroupBy("order_type; DROP TABLE tracked_entities"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.normalizeAndValidateGroupBy("dim:donor_carrier' OR '1'='1"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.normalizeAndValidateGroupBy("non_existent_column"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void prettifiesCamelCaseAndSnakeCaseCustomDimensionLabels() {
        assertThat(SliceExplorerService.prettifyDimensionLabel("SalesChannel")).isEqualTo("Sales Channel");
        assertThat(SliceExplorerService.prettifyDimensionLabel("donor_carrier")).isEqualTo("Donor Carrier");
        assertThat(SliceExplorerService.prettifyDimensionLabel("dealerCode")).isEqualTo("Dealer Code");
        assertThat(SliceExplorerService.prettifyDimensionLabel("SKU")).isEqualTo("SKU");
    }

    @Test
    void excludesInternalFalloutCounterAttributeKeys() {
        assertThat(SliceExplorerService.isInternalAttributeKey("total_fallout_count")).isTrue();
        assertThat(SliceExplorerService.isInternalAttributeKey("repeat_fallout_count")).isTrue();
        assertThat(SliceExplorerService.isInternalAttributeKey("total_fallout_duration_ms")).isTrue();
        assertThat(SliceExplorerService.isInternalAttributeKey("TOTAL_FALLOUT_COUNT")).isTrue();
        assertThat(SliceExplorerService.isInternalAttributeKey("fallout_recovery_state")).isTrue();
        assertThat(SliceExplorerService.isInternalAttributeKey("fallout_resolved_at")).isTrue();

        assertThat(SliceExplorerService.isInternalAttributeKey("SalesChannel")).isFalse();
        assertThat(SliceExplorerService.isInternalAttributeKey("donor_carrier")).isFalse();
        assertThat(SliceExplorerService.isInternalAttributeKey("dealerCode")).isFalse();
    }

    @Test
    void sliceBreakdownRunsConcurrentlyAndReturnsCleanResponse() {
        Instant to = Instant.now();
        Instant from = to.minusSeconds(3600);
        SliceBreakdownResponse response = service.getSliceBreakdown(
                "order_type",
                from,
                to,
                24,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                Map.of(),
                25);

        assertThat(response).isNotNull();
        assertThat(response.groupBy()).isEqualTo("order_type");
        assertThat(response.slices()).isEmpty();
        assertThat(response.totals().totalOrders()).isZero();
        assertThat(response.totals().slaAttainmentPct()).isEqualTo(100.0);
        assertThat(response.clickhouseEnriched()).isTrue();

        // Repeat call within 10s TTL hits the bounded response cache
        SliceBreakdownResponse cached = service.getSliceBreakdown(
                "order_type",
                from,
                to,
                24,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                Map.of(),
                25);
        assertThat(cached).isSameAs(response);
    }

    @Test
    void sharedClickHouseCircuitBreakerSkipsClickHouseImmediatelyWhenOpen() {
        NamedParameterJdbcTemplate pg = mock(NamedParameterJdbcTemplate.class);
        NamedParameterJdbcTemplate ch = mock(NamedParameterJdbcTemplate.class);
        ClickHouseCircuitBreaker sharedBreaker = new ClickHouseCircuitBreaker();
        sharedBreaker.trip();

        SliceExplorerService breakerService = new SliceExplorerService(
                pg, ch, new AnalyticsQueryBuilder(), sharedBreaker);
        try {
            Instant to = Instant.now();
            Instant from = to.minusSeconds(3600);
            SliceBreakdownResponse response = breakerService.getSliceBreakdown(
                    "order_type",
                    from,
                    to,
                    24,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    Map.of(),
                    25);

            assertThat(response.clickhouseEnriched()).isFalse();
            assertThat(response.querySource()).isEqualTo("PG_PARTITION_PRUNED");
            verifyNoInteractions(ch);
        } finally {
            breakerService.shutdownExecutor();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void getFacetsLoadsMilestonesAndHitsCaffeineCacheOnRepeatCalls() throws Exception {
        NamedParameterJdbcTemplate pg = mock(NamedParameterJdbcTemplate.class);
        NamedParameterJdbcTemplate ch = mock(NamedParameterJdbcTemplate.class);

        when(pg.queryForList(anyString(), any(MapSqlParameterSource.class), eq(String.class)))
                .thenReturn(List.of("SALES_UPGRADE"));

        ResultSet milestoneRs = mock(ResultSet.class);
        when(milestoneRs.getString("template_id")).thenReturn("TMPL_FULFILLMENT_SHIP");
        when(milestoneRs.getString("display_name")).thenReturn("Ship Device");
        when(milestoneRs.getString("domain")).thenReturn("FULFILLMENT");
        when(milestoneRs.getLong("active_cnt")).thenReturn(12L);
        when(milestoneRs.getLong("total_cnt")).thenReturn(84L);

        when(pg.query(contains("FROM entity_milestones em"), any(MapSqlParameterSource.class), any(RowMapper.class)))
                .thenAnswer(inv -> {
                    RowMapper<AnalyticsFacetsResponse.MilestoneFacet> mapper = inv.getArgument(2);
                    return List.of(mapper.mapRow(milestoneRs, 0));
                });

        SliceExplorerService facetsService = new SliceExplorerService(pg, ch, new AnalyticsQueryBuilder());
        try {
            AnalyticsFacetsResponse first = facetsService.getFacets(false);
            assertThat(first.milestones()).hasSize(1);
            AnalyticsFacetsResponse.MilestoneFacet facet = first.milestones().get(0);
            assertThat(facet.templateId()).isEqualTo("TMPL_FULFILLMENT_SHIP");
            assertThat(facet.displayName()).isEqualTo("Ship Device");
            assertThat(facet.domain()).isEqualTo("FULFILLMENT");
            assertThat(facet.activeCount()).isEqualTo(12L);
            assertThat(facet.totalCount()).isEqualTo(84L);

            // Second call without forceRefresh hits Caffeine cache (same instance, no extra PG query)
            AnalyticsFacetsResponse second = facetsService.getFacets(false);
            assertThat(second).isSameAs(first);
            verify(pg, times(1))
                    .query(contains("FROM entity_milestones em"), any(MapSqlParameterSource.class), any(RowMapper.class));

            // forceRefresh=true bypasses Caffeine cache and queries PG again
            AnalyticsFacetsResponse refreshed = facetsService.getFacets(true);
            assertThat(refreshed).isNotSameAs(first);
            assertThat(refreshed.milestones()).hasSize(1);
            verify(pg, times(2))
                    .query(contains("FROM entity_milestones em"), any(MapSqlParameterSource.class), any(RowMapper.class));
        } finally {
            facetsService.shutdownExecutor();
        }
    }
}
