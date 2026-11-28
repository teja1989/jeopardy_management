package com.jeopardy.api.fallouts.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jeopardy.api.fallouts.FalloutWorkQueueRepository;
import com.jeopardy.api.fallouts.FalloutWorkQueueService;
import com.jeopardy.api.fallouts.routing.FalloutRoutingDtos.ClearRequest;
import com.jeopardy.api.fallouts.routing.FalloutRoutingDtos.MoveRequest;
import com.jeopardy.api.fallouts.routing.FalloutRoutingDtos.RuleRequest;
import com.jeopardy.api.fallouts.routing.FalloutRoutingDtos.TeamRequest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

/**
 * Fallout routing against a real PostgreSQL, in a throwaway schema migrated by the real Flyway scripts (V1..V4),
 * so seeded data is never touched. Skipped unless JEOPARDY_TEST_PG_URL is set (CI sets it).
 */
class FalloutRoutingIntegrationTest {

    private static final String URL = System.getenv("JEOPARDY_TEST_PG_URL");
    private static final String USER = System.getenv().getOrDefault("JEOPARDY_TEST_PG_USER", "jeopardy");
    private static final String PASSWORD = System.getenv().getOrDefault("JEOPARDY_TEST_PG_PASSWORD", "jeopardy");
    private static final String ESIM = "TMPL_ESIM_ACTIVATION";
    private static final String BILLING = "TMPL_BILLING_SYNC";

    private String schema;
    private NamedParameterJdbcTemplate jdbc;
    private FalloutRoutingService service;
    private FalloutWorkQueueRepository workQueue;

    @BeforeEach
    void setUp() {
        Assumptions.assumeTrue(URL != null && !URL.isBlank(), "JEOPARDY_TEST_PG_URL not set");
        schema = "rt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DriverManagerDataSource ds = new DriverManagerDataSource(
                URL + (URL.contains("?") ? "&" : "?") + "currentSchema=" + schema, USER, PASSWORD);
        Flyway.configure().dataSource(ds).schemas(schema).locations("classpath:db/migration").load().migrate();
        jdbc = new NamedParameterJdbcTemplate(ds);
        service = new FalloutRoutingService(new FalloutRoutingRepository(jdbc));
        workQueue = new FalloutWorkQueueRepository(jdbc, new ObjectMapper());

        jdbc.getJdbcTemplate().update("""
                INSERT INTO config_milestone_templates (template_id, version, default_display_name, domain, definition_jsonb)
                VALUES ('TMPL_ESIM_ACTIVATION', 1, 'Device Activation', 'PROVISIONING', '{}'),
                       ('TMPL_BILLING_SYNC', 1, 'Billing Updates', 'BILLING', '{}')
                """);
        jdbc.getJdbcTemplate().update("""
                INSERT INTO config_journey_blueprints (blueprint_id, version, entity_level, order_type, definition_jsonb)
                VALUES ('BP_TEST', 1, 'ORDER', 'SALES',
                        '{"steps":[{"stepId":"S1","displayName":"iPhone eSIM Activation","useTemplate":"TMPL_ESIM_ACTIVATION"},
                                   {"stepId":"S2","displayName":"BYOD eSIM Activation","useTemplate":"TMPL_ESIM_ACTIVATION"}]}')
                """);
        //            id      template  error code           status       event queue (Flowable / engine)
        fallout("F-OPEN-1", ESIM, "ESIM_SMDP_TIMEOUT", "OPEN", "OPS_L1", null);
        fallout("F-OPEN-503", ESIM, "PARTNER_API_503", "IN_QUEUE", "PARTNER_OPS_L2", null);
        fallout("F-RESOLVED", ESIM, "ESIM_SMDP_TIMEOUT", "RESOLVED", "OPS_L1", null);
        fallout("F-COALESCED", ESIM, "ESIM_SMDP_TIMEOUT", "RESOLVED", "OPS_L1", "COALESCED_TO_BPMN:F-OPEN-1");
        fallout("F-BILLING", BILLING, "BILL_TIMEOUT", "OPEN", null, null);
    }

    @AfterEach
    void dropSchema() {
        if (schema != null && jdbc != null) {
            new JdbcTemplate(new DriverManagerDataSource(URL, USER, PASSWORD)).execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }

    @Test
    void withoutRulesTheEventQueueIsKept() {
        assertThat(owner("F-OPEN-1")).isEqualTo("OPS_L1");
        assertThat(source("F-OPEN-1")).isEqualTo("EVENT");
        assertThat(owner("F-BILLING")).isEqualTo("UNASSIGNED");
        assertThat(source("F-BILLING")).isEqualTo("NONE");
    }

    @Test
    void ruleMovesOpenFalloutsOverridesFlowableAndKeepsResolvedHistory() {
        teams();
        var result = service.createRule(new RuleRequest(ESIM, null, "PROVISIONING"), "admin");

        assertThat(result.movedOpenFallouts()).isEqualTo(2);           // F-OPEN-1 and F-OPEN-503 (Flowable queue overridden)
        assertThat(owner("F-OPEN-1")).isEqualTo("PROVISIONING");
        assertThat(owner("F-OPEN-503")).isEqualTo("PROVISIONING");
        assertThat(source("F-OPEN-1")).isEqualTo("RULE");
        assertThat(owner("F-RESOLVED")).isEqualTo("OPS_L1");          // history frozen before the change
        assertThat(source("F-RESOLVED")).isEqualTo("FROZEN");
        assertThat(owner("F-BILLING")).isEqualTo("UNASSIGNED");         // other milestone untouched
        assertThat(service.assignment("F-OPEN-1").history())
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.source()).isEqualTo("RULE_CHANGE");
                    assertThat(e.fromTeam()).isEqualTo("OPS_L1");
                    assertThat(e.toTeam()).isEqualTo("PROVISIONING");
                    assertThat(e.actor()).isEqualTo("admin");
                });

        // Most specific rule wins: milestone + error code beats milestone alone.
        var specific = service.createRule(new RuleRequest(ESIM, "PARTNER_API_503", "PARTNER_OPS"), "admin");
        assertThat(specific.movedOpenFallouts()).isEqualTo(1);
        assertThat(owner("F-OPEN-503")).isEqualTo("PARTNER_OPS");
        assertThat(owner("F-OPEN-1")).isEqualTo("PROVISIONING");

        // Changing the milestone-wide rule moves its open fallouts; resolved history still does not move.
        var changed = service.updateRule(result.rule().ruleId(), new RuleRequest(ESIM, null, "NETWORK_OPS"), "admin2");
        assertThat(changed.movedOpenFallouts()).isEqualTo(1);
        assertThat(owner("F-OPEN-1")).isEqualTo("NETWORK_OPS");
        assertThat(owner("F-RESOLVED")).isEqualTo("OPS_L1");

        // Deleting the specific rule falls back to the milestone rule.
        assertThat(service.deleteRule(specific.rule().ruleId(), "admin")).isEqualTo(1);
        assertThat(owner("F-OPEN-503")).isEqualTo("NETWORK_OPS");

        var overview = service.overview();
        assertThat(overview.rules()).singleElement().satisfies(r -> {
            assertThat(r.milestoneName()).isEqualTo("Device Activation");
            assertThat(r.openCount()).isEqualTo(2);
        });
        assertThat(overview.uncovered()).extracting(FalloutRoutingDtos.UncoveredMilestone::templateId).containsExactly(BILLING);
        assertThat(overview.milestones()).anySatisfy(m -> {
            assertThat(m.templateId()).isEqualTo(ESIM);
            assertThat(m.journeySteps()).containsExactly("BYOD eSIM Activation", "iPhone eSIM Activation");
        });
    }

    @Test
    void manualMoveWinsOverRulesUntilClearedAndIsAudited() {
        teams();
        service.createRule(new RuleRequest(ESIM, null, "PROVISIONING"), "admin");

        var moved = service.move("F-OPEN-1", new MoveRequest("PARTNER_OPS", "Partner confirmed the outage"), "agent.a");
        assertThat(moved.teamId()).isEqualTo("PARTNER_OPS");
        assertThat(moved.source()).isEqualTo("MANUAL");

        // A later rule change does not undo a manual move.
        long ruleId = service.overview().rules().getFirst().ruleId();
        assertThat(service.updateRule(ruleId, new RuleRequest(ESIM, null, "NETWORK_OPS"), "admin").movedOpenFallouts())
                .isEqualTo(1); // only F-OPEN-503
        assertThat(owner("F-OPEN-1")).isEqualTo("PARTNER_OPS");

        var cleared = service.clearManual("F-OPEN-1", new ClearRequest("Back to normal routing"), "agent.b");
        assertThat(cleared.teamId()).isEqualTo("NETWORK_OPS");
        assertThat(cleared.history()).extracting(FalloutRoutingDtos.AssignmentEvent::source)
                .containsExactly("MANUAL_CLEAR", "MANUAL", "RULE_CHANGE");
        assertThat(cleared.history().get(1).reason()).isEqualTo("Partner confirmed the outage");
    }

    @Test
    void rejectsUnsafeOrInvalidChanges() {
        teams();
        service.createRule(new RuleRequest(ESIM, null, "PROVISIONING"), "admin");

        assertStatus(() -> service.move("F-RESOLVED", new MoveRequest("PARTNER_OPS", "too late"), "a"), HttpStatus.CONFLICT);
        assertStatus(() -> service.move("NOPE", new MoveRequest("PARTNER_OPS", "missing"), "a"), HttpStatus.NOT_FOUND);
        assertStatus(() -> service.move("F-OPEN-1", new MoveRequest("OPS_L1", "not a team"), "a"), HttpStatus.UNPROCESSABLE_ENTITY);
        assertThatThrownBy(() -> service.move("F-OPEN-1", new MoveRequest("PARTNER_OPS", "x"), "a"))
                .isInstanceOf(IllegalArgumentException.class);                            // reason required
        assertThatThrownBy(() -> service.move("F-OPEN-1'; DROP TABLE x;--", new MoveRequest("PARTNER_OPS", "valid reason"), "a"))
                .isInstanceOf(IllegalArgumentException.class);
        assertStatus(() -> service.createRule(new RuleRequest(ESIM, null, "PARTNER_OPS"), "a"), HttpStatus.CONFLICT);
        assertStatus(() -> service.createRule(new RuleRequest("TMPL_TYPO", null, "PARTNER_OPS"), "a"), HttpStatus.UNPROCESSABLE_ENTITY);
        assertStatus(() -> service.createTeam(new TeamRequest("PROVISIONING", "Dup", null, true), "a"), HttpStatus.CONFLICT);
        assertThatThrownBy(() -> service.createTeam(new TeamRequest("bad id!", "Bad", null, true), "a"))
                .isInstanceOf(IllegalArgumentException.class);
        // A team that still owns rules cannot be retired; one without rules can, and then cannot receive work.
        assertStatus(() -> service.updateTeam("PROVISIONING", new TeamRequest(null, null, null, false), "a"), HttpStatus.CONFLICT);
        assertThat(service.updateTeam("NETWORK_OPS", new TeamRequest(null, null, null, false), "a").active()).isFalse();
        assertStatus(() -> service.move("F-OPEN-1", new MoveRequest("NETWORK_OPS", "retired team"), "a"), HttpStatus.UNPROCESSABLE_ENTITY);
        assertStatus(() -> service.createRule(new RuleRequest(BILLING, null, "NETWORK_OPS"), "a"), HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @Test
    void workQueueFiltersAndCountsByRoutedTeam() {
        teams();
        service.createRule(new RuleRequest(ESIM, "PARTNER_API_503", "PARTNER_OPS"), "admin");

        var q = new FalloutWorkQueueRepository.Query(FalloutWorkQueueService.StatusGroup.OPEN,
                "PARTNER_OPS", null, null, null, null, true, 20, 0);
        assertThat(workQueue.findItems(q)).singleElement().satisfies(i -> {
            assertThat(i.falloutId()).isEqualTo("F-OPEN-503");
            assertThat(i.assignedQueue()).isEqualTo("PARTNER_OPS");
            assertThat(i.assignedQueueName()).isEqualTo("Partner Ops");
            assertThat(i.assignmentSource()).isEqualTo("RULE");
            assertThat(i.eventQueue()).isEqualTo("PARTNER_OPS_L2");
        });
        var all = new FalloutWorkQueueRepository.Query(FalloutWorkQueueService.StatusGroup.OPEN,
                null, null, null, null, null, true, 20, 0);
        assertThat(workQueue.openFacet(all, "assigned_group"))
                .anySatisfy(f -> {
                    assertThat(f.value()).isEqualTo("PARTNER_OPS");
                    assertThat(f.label()).isEqualTo("Partner Ops");
                    assertThat(f.openCount()).isEqualTo(1);
                });
        // Active teams with no work still get a tile.
        assertThat(workQueue.queueStats(Instant.now().minus(7, ChronoUnit.DAYS)))
                .anySatisfy(s -> {
                    assertThat(s.assignedQueue()).isEqualTo("NETWORK_OPS");
                    assertThat(s.displayName()).isEqualTo("Network Ops");
                    assertThat(s.openCount()).isZero();
                });
    }

    private void teams() {
        service.createTeam(new TeamRequest("provisioning", "Provisioning", "eSIM and activation", true), "admin");
        service.createTeam(new TeamRequest("PARTNER_OPS", "Partner Ops", null, true), "admin");
        service.createTeam(new TeamRequest("NETWORK_OPS", "Network Ops", null, true), "admin");
    }

    private void fallout(String id, String template, String error, String status, String queue, String resolution) {
        jdbc.update("""
                INSERT INTO entity_fallouts (fallout_id, created_at, entity_key, template_id, error_code, fallout_status,
                                             assigned_group, resolution_action, opened_at, resolved_at, updated_at)
                VALUES (:id, NOW(), :key, :t, :e, :s, :q, :r, NOW() - INTERVAL '2 hours',
                        CASE WHEN :s IN ('RESOLVED', 'CANCELLED') THEN NOW() END, NOW())
                """, new MapSqlParameterSource("id", id).addValue("key", "ORD-" + id).addValue("t", template)
                .addValue("e", error).addValue("s", status).addValue("q", queue).addValue("r", resolution));
    }

    private String owner(String falloutId) {
        return service.assignment(falloutId).teamId();
    }

    private String source(String falloutId) {
        return service.assignment(falloutId).source();
    }

    private static void assertStatus(Runnable call, HttpStatus status) {
        assertThatThrownBy(call::run)
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(status));
    }
}
