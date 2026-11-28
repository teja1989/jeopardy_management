package com.jeopardy.api.fallouts;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Runs every work-queue query against a real PostgreSQL migrated by Flyway (V1..). Skipped unless
 * JEOPARDY_TEST_PG_URL is set. Catches SQL that mocks cannot (e.g. text-block whitespace, CTE/lateral syntax).
 */
class FalloutWorkQueueRepositoryIntegrationTest {

    private static final String URL = System.getenv("JEOPARDY_TEST_PG_URL");

    @Test
    void allQueriesExecuteAndRespectFilters() {
        Assumptions.assumeTrue(URL != null && !URL.isBlank(), "JEOPARDY_TEST_PG_URL not set");
        DriverManagerDataSource ds = new DriverManagerDataSource(URL,
                System.getenv().getOrDefault("JEOPARDY_TEST_PG_USER", "jeopardy"),
                System.getenv().getOrDefault("JEOPARDY_TEST_PG_PASSWORD", "jeopardy"));
        // Self-contained: apply the real migrations (idempotent; adopts an existing schema at V1).
        org.flywaydb.core.Flyway.configure().dataSource(ds).locations("classpath:db/migration")
                .baselineOnMigrate(true).baselineVersion("1").load().migrate();
        FalloutWorkQueueRepository repo = new FalloutWorkQueueRepository(new NamedParameterJdbcTemplate(ds), new ObjectMapper());

        for (FalloutWorkQueueService.StatusGroup g : FalloutWorkQueueService.StatusGroup.values()) {
            var q = new FalloutWorkQueueRepository.Query(g, null, null, null, null, null, true, 20, 0);
            var items = repo.findItems(q);
            assertThat(repo.count(q)).isGreaterThanOrEqualTo(items.size());
            assertThat(items).allMatch(i -> i.resolutionAction() == null
                    || !i.resolutionAction().startsWith("COALESCED_TO_BPMN:"));
            repo.openFacet(q, "assigned_group");
            repo.openFacet(q, "error_code");
        }
        var filtered = new FalloutWorkQueueRepository.Query(FalloutWorkQueueService.StatusGroup.ALL,
                "NO_SUCH_QUEUE", "NO_SUCH_ERROR", "COMPANION", "NO_SUCH_TYPE", "nothing", false, 5, 0);
        assertThat(repo.findItems(filtered)).isEmpty();
        assertThat(repo.count(filtered)).isZero();
        repo.queueStats(Instant.now().minus(7, ChronoUnit.DAYS));
    }
}
