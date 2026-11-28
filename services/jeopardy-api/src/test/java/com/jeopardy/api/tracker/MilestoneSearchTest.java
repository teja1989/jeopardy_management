package com.jeopardy.api.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jeopardy.api.analytics.JourneyScope;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

class MilestoneSearchTest {

    private NamedParameterJdbcTemplate postgresJdbc;
    private NamedParameterJdbcTemplate clickhouseJdbc;
    private TrackerRepository repository;

    @BeforeEach
    void setUp() {
        postgresJdbc = mock(NamedParameterJdbcTemplate.class);
        clickhouseJdbc = mock(NamedParameterJdbcTemplate.class);
        repository = new TrackerRepository(postgresJdbc, clickhouseJdbc, new ObjectMapper());
    }

    @Test
    void milestoneStatusFilterParsesCanonicalValuesAndGeneratesConstantSqlPredicates() {
        assertThat(MilestoneStatusFilter.parse(null)).isEqualTo(MilestoneStatusFilter.ANY);
        assertThat(MilestoneStatusFilter.parse("   ")).isEqualTo(MilestoneStatusFilter.ANY);
        assertThat(MilestoneStatusFilter.ANY.isUnfiltered()).isTrue();
        assertThat(MilestoneStatusFilter.ANY.sqlPredicate("em")).isEmpty();

        assertThat(MilestoneStatusFilter.parse("active")).isEqualTo(MilestoneStatusFilter.ACTIVE);
        assertThat(MilestoneStatusFilter.ACTIVE.sqlPredicate("em"))
                .isEqualTo("em.status IN ('IN_PROGRESS', 'WARNING', 'JEOPARDY', 'IN_FALLOUT', 'BREACHED', 'PAUSED')");

        assertThat(MilestoneStatusFilter.parse("ATTENTION")).isEqualTo(MilestoneStatusFilter.ATTENTION);
        assertThat(MilestoneStatusFilter.ATTENTION.sqlPredicate("em"))
                .isEqualTo("em.status IN ('WARNING', 'JEOPARDY', 'IN_FALLOUT', 'BREACHED')");

        assertThat(MilestoneStatusFilter.parse("completed")).isEqualTo(MilestoneStatusFilter.COMPLETED);
        assertThat(MilestoneStatusFilter.COMPLETED.sqlPredicate("em"))
                .isEqualTo("em.status = 'COMPLETED'");

        assertThat(MilestoneStatusFilter.parse("breached")).isEqualTo(MilestoneStatusFilter.BREACHED);
        assertThat(MilestoneStatusFilter.BREACHED.sqlPredicate("em"))
                .isEqualTo("em.status = 'BREACHED'");

        assertThatThrownBy(() -> MilestoneStatusFilter.parse("BOGUS_STATE"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid milestoneStatus");

        assertThatThrownBy(() -> MilestoneStatusFilter.ACTIVE.sqlPredicate("em; DROP TABLE entity_milestones"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid SQL table alias");
    }

    @Test
    void genericIdPrefixDetectionMatchesArbitraryPrefixesAndRejectsMultiWordText() {
        assertThat(TrackerRepository.looksLikeIdPrefix("ORD-88412")).isTrue();
        assertThat(TrackerRepository.looksLikeIdPrefix("ORD-88412:ITM-1")).isTrue();
        assertThat(TrackerRepository.looksLikeIdPrefix("INS-77301")).isTrue();
        assertThat(TrackerRepository.looksLikeIdPrefix("TRD-55091")).isTrue();
        assertThat(TrackerRepository.looksLikeIdPrefix("WO-991")).isTrue();
        assertThat(TrackerRepository.looksLikeIdPrefix("ACC-90125")).isTrue();

        assertThat(TrackerRepository.looksLikeIdPrefix("iPhone 18 Pro")).isFalse();
        assertThat(TrackerRepository.looksLikeIdPrefix("Warehouse Pick")).isFalse();
        assertThat(TrackerRepository.looksLikeIdPrefix("A-123")).isFalse();
        assertThat(TrackerRepository.looksLikeIdPrefix("   ")).isFalse();
        assertThat(TrackerRepository.looksLikeIdPrefix(null)).isFalse();
    }

    @Test
    void templateIdDetectionDistinguishesCanonicalCodesFromDisplayNames() {
        assertThat(TrackerRepository.looksLikeTemplateId("TMPL_FULFILLMENT_SHIP")).isTrue();
        assertThat(TrackerRepository.looksLikeTemplateId("TPL_BILLING_CREDIT")).isTrue();
        assertThat(TrackerRepository.looksLikeTemplateId("CARRIER_HANDOFF")).isTrue();

        assertThat(TrackerRepository.looksLikeTemplateId("Warehouse Pick")).isFalse();
        assertThat(TrackerRepository.looksLikeTemplateId("shipping")).isFalse();
        assertThat(TrackerRepository.looksLikeTemplateId("")).isFalse();
        assertThat(TrackerRepository.looksLikeTemplateId(null)).isFalse();
    }

    @Test
    @SuppressWarnings("unchecked")
    void searchQueueGeneratesSinglePassCteWithMilestonePartitionPruningAndJourneyRole() {
        List<String> capturedSql = new ArrayList<>();
        List<MapSqlParameterSource> capturedParams = new ArrayList<>();

        when(postgresJdbc.query(anyString(), any(MapSqlParameterSource.class), any(RowMapper.class)))
                .thenAnswer(inv -> {
                    capturedSql.add(inv.getArgument(0));
                    capturedParams.add(inv.getArgument(1));
                    return List.of();
                });

        Instant from = Instant.parse("2026-11-01T00:00:00Z");
        Instant to = Instant.parse("2026-11-28T23:59:59Z");

        QueueSearchResponse response = repository.searchQueue(
                "INS-77301", null, null, null, null, null, null, null,
                null, null, null, null, Map.of(), from, to, "attention",
                50, 0, "TMPL_FULFILLMENT_SHIP", MilestoneStatusFilter.ACTIVE, JourneyScope.COMPANION);

        assertThat(response.items()).isEmpty();
        assertThat(response.totalCount()).isZero();
        verify(postgresJdbc, never()).queryForObject(anyString(), any(MapSqlParameterSource.class), eq(Long.class));

        assertThat(capturedSql).hasSize(1);
        String sql = capturedSql.get(0);
        assertThat(sql).contains("WITH matched AS (");
        assertThat(sql).contains("COUNT(*) OVER() AS total_count");
        assertThat(sql).contains("entity_key LIKE :qPrefix");
        assertThat(sql).contains("AND journey_role = :journeyRole");
        assertThat(sql).contains("EXISTS (SELECT 1 FROM entity_milestones em WHERE em.entity_key = tracked_entities.entity_key");
        assertThat(sql).contains("AND em.created_at >= :fromTs");
        assertThat(sql).contains("AND em.created_at <= :toTs");
        assertThat(sql).contains("AND em.template_id = :milestoneTemplateId");
        assertThat(sql).contains("AND em.status IN ('IN_PROGRESS', 'WARNING', 'JEOPARDY', 'IN_FALLOUT', 'BREACHED', 'PAUSED')");

        MapSqlParameterSource params = capturedParams.get(0);
        assertThat(params.getValue("qPrefix")).isEqualTo("INS-77301%");
        assertThat(params.getValue("milestoneTemplateId")).isEqualTo("TMPL_FULFILLMENT_SHIP");
        assertThat(params.getValue("journeyRole")).isEqualTo("COMPANION");
        assertThat(params.getValue("fromTs")).isEqualTo(Timestamp.from(from));
        assertThat(params.getValue("toTs")).isEqualTo(Timestamp.from(to));
    }

    @Test
    @SuppressWarnings("unchecked")
    void searchQueueUsesDisplayNamePrefixLookupForFreeTextMilestoneQueries() {
        List<String> capturedSql = new ArrayList<>();
        List<MapSqlParameterSource> capturedParams = new ArrayList<>();

        when(postgresJdbc.query(anyString(), any(MapSqlParameterSource.class), any(RowMapper.class)))
                .thenAnswer(inv -> {
                    capturedSql.add(inv.getArgument(0));
                    capturedParams.add(inv.getArgument(1));
                    return List.of();
                });

        repository.searchQueue(
                null, null, null, null, null, null, null, null,
                null, null, null, null, Map.of(), null, null, "newest",
                25, 0, "Warehouse Pick", MilestoneStatusFilter.ATTENTION, JourneyScope.ALL);

        assertThat(capturedSql).hasSize(1);
        String sql = capturedSql.get(0);
        assertThat(sql).contains("AND (em.template_id = :milestoneExact OR LOWER(em.display_name) LIKE :milestoneNameLike)");
        assertThat(sql).contains("AND em.status IN ('WARNING', 'JEOPARDY', 'IN_FALLOUT', 'BREACHED')");
        assertThat(sql).doesNotContain("journey_role = :journeyRole");

        MapSqlParameterSource params = capturedParams.get(0);
        assertThat(params.getValue("milestoneExact")).isEqualTo("Warehouse Pick");
        assertThat(params.getValue("milestoneNameLike")).isEqualTo("warehouse pick%");
    }

    @Test
    @SuppressWarnings("unchecked")
    void searchQueueBatchEnrichesMatchedMilestoneAndReadsTotalCountFromSinglePassWindow() throws Exception {
        Instant now = Instant.parse("2026-11-28T10:00:00Z");
        Instant breachAt = Instant.parse("2026-11-28T11:30:00Z");

        ResultSet entityRs1 = mockEntityRow("ORD-100", now, 42L);
        ResultSet entityRs2 = mockEntityRow("ORD-200", now, 42L);

        ResultSet matchedRs1 = mockMatchedMilestoneRow(
                "ORD-100", "MS-SHIP-1", "TMPL_FULFILLMENT_SHIP", "Carrier Shipped", "BREACHED", breachAt, "ERR_CARRIER_503");
        ResultSet matchedRs2 = mockMatchedMilestoneRow(
                "ORD-200", "MS-SHIP-2", "TMPL_FULFILLMENT_SHIP", "Carrier Shipped", "BREACHED", breachAt, null);

        List<String> capturedSql = new ArrayList<>();
        List<MapSqlParameterSource> capturedParams = new ArrayList<>();

        when(postgresJdbc.query(anyString(), any(MapSqlParameterSource.class), any(RowMapper.class)))
                .thenAnswer(inv -> {
                    String sql = inv.getArgument(0);
                    MapSqlParameterSource params = inv.getArgument(1);
                    RowMapper<Object> mapper = inv.getArgument(2);
                    capturedSql.add(sql);
                    capturedParams.add(params);
                    if (sql.contains("WITH matched AS")) {
                        return List.of(mapper.mapRow(entityRs1, 0), mapper.mapRow(entityRs2, 1));
                    }
                    return List.of(mapper.mapRow(matchedRs1, 0), mapper.mapRow(matchedRs2, 1));
                });

        QueueSearchResponse response = repository.searchQueue(
                null, null, null, null, null, null, null, null,
                null, null, null, null, Map.of(), null, null, "attention",
                50, 0, "TMPL_FULFILLMENT_SHIP", MilestoneStatusFilter.BREACHED, JourneyScope.CUSTOMER);

        assertThat(response.totalCount()).isEqualTo(42L);
        assertThat(response.items()).hasSize(2);
        verify(postgresJdbc, never()).queryForObject(anyString(), any(MapSqlParameterSource.class), eq(Long.class));

        EntitySummaryDto first = response.items().get(0);
        assertThat(first.entityKey()).isEqualTo("ORD-100");
        assertThat(first.matchedMilestone()).isNotNull();
        assertThat(first.matchedMilestone().milestoneId()).isEqualTo("MS-SHIP-1");
        assertThat(first.matchedMilestone().templateId()).isEqualTo("TMPL_FULFILLMENT_SHIP");
        assertThat(first.matchedMilestone().displayName()).isEqualTo("Carrier Shipped");
        assertThat(first.matchedMilestone().status()).isEqualTo("BREACHED");
        assertThat(first.matchedMilestone().slaBreachAt()).isEqualTo(breachAt);
        assertThat(first.matchedMilestone().lastErrorCode()).isEqualTo("ERR_CARRIER_503");

        EntitySummaryDto second = response.items().get(1);
        assertThat(second.entityKey()).isEqualTo("ORD-200");
        assertThat(second.matchedMilestone()).isNotNull();
        assertThat(second.matchedMilestone().milestoneId()).isEqualTo("MS-SHIP-2");
        assertThat(second.matchedMilestone().lastErrorCode()).isNull();

        assertThat(capturedSql).hasSize(2);
        assertThat(capturedSql.get(1)).contains("WHERE em.entity_key IN (:matchedEntityKeys)");
        assertThat(capturedSql.get(1)).contains("AND em.template_id = :milestoneTemplateId");
        assertThat(capturedSql.get(1)).contains("AND em.status = 'BREACHED'");
        assertThat((List<String>) capturedParams.get(1).getValue("matchedEntityKeys"))
                .containsExactly("ORD-100", "ORD-200");
    }

    @Test
    @SuppressWarnings("unchecked")
    void searchQueueRunsFallbackCountOnlyWhenOffsetPastEndProducesEmptyPage() {
        when(postgresJdbc.query(anyString(), any(MapSqlParameterSource.class), any(RowMapper.class)))
                .thenReturn(List.of());
        when(postgresJdbc.queryForObject(anyString(), any(MapSqlParameterSource.class), eq(Long.class)))
                .thenReturn(75L);

        QueueSearchResponse response = repository.searchQueue(
                null, null, null, null, null, null, null, null,
                null, null, null, null, Map.of(), null, null, "attention",
                50, 100, null, MilestoneStatusFilter.ANY, JourneyScope.ALL);

        assertThat(response.items()).isEmpty();
        assertThat(response.totalCount()).isEqualTo(75L);
        verify(postgresJdbc, times(1))
                .queryForObject(anyString(), any(MapSqlParameterSource.class), eq(Long.class));
    }

    private static ResultSet mockEntityRow(String entityKey, Instant now, long totalCount) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        Timestamp ts = Timestamp.from(now);
        when(rs.getLong("total_count")).thenReturn(totalCount);
        when(rs.getString("entity_key")).thenReturn(entityKey);
        when(rs.getObject("created_at")).thenReturn(ts);
        when(rs.getString("entity_level")).thenReturn("ORDER");
        when(rs.getString("order_family")).thenReturn("WIRELESS_NEW");
        when(rs.getString("order_type")).thenReturn("SALES_NEW_LINE");
        when(rs.getString("item_type")).thenReturn("HANDSET_5G");
        when(rs.getString("parent_entity_key")).thenReturn(null);
        when(rs.getString("customer_id")).thenReturn("ACC-100");
        when(rs.getString("subscriber_id")).thenReturn("SUB-100");
        when(rs.getString("account_type")).thenReturn("RESIDENTIAL");
        when(rs.getString("channel")).thenReturn("WEB");
        when(rs.getString("region")).thenReturn("US-EAST");
        when(rs.getString("journey_id")).thenReturn("JRN-" + entityKey);
        when(rs.getString("blueprint_id")).thenReturn("bp-sales");
        when(rs.getObject("blueprint_version")).thenReturn(1);
        when(rs.getInt("blueprint_version")).thenReturn(1);
        when(rs.getString("status")).thenReturn("BREACHED");
        when(rs.getString("jeopardy_severity")).thenReturn("BREACHED");
        when(rs.getBoolean("has_active_fallout")).thenReturn(false);
        when(rs.getObject("predicted_p50_at")).thenReturn(ts);
        when(rs.getObject("predicted_p90_at")).thenReturn(ts);
        when(rs.getObject("breach_probability")).thenReturn(0.92);
        when(rs.getDouble("breach_probability")).thenReturn(0.92);
        when(rs.getString("attributes_jsonb")).thenReturn("{}");
        when(rs.getObject("last_event_time")).thenReturn(ts);
        when(rs.getObject("updated_at")).thenReturn(ts);
        when(rs.getObject("closed_at")).thenReturn(null);
        return rs;
    }

    private static ResultSet mockMatchedMilestoneRow(
            String entityKey,
            String milestoneId,
            String templateId,
            String displayName,
            String status,
            Instant slaBreachAt,
            String lastErrorCode) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        when(rs.getString("entity_key")).thenReturn(entityKey);
        when(rs.getString("milestone_id")).thenReturn(milestoneId);
        when(rs.getString("template_id")).thenReturn(templateId);
        when(rs.getString("display_name")).thenReturn(displayName);
        when(rs.getString("status")).thenReturn(status);
        when(rs.getObject("sla_breach_at")).thenReturn(slaBreachAt != null ? Timestamp.from(slaBreachAt) : null);
        when(rs.getString("last_error_code")).thenReturn(lastErrorCode);
        return rs;
    }
}
