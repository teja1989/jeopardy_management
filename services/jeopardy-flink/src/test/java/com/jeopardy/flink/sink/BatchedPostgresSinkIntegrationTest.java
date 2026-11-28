package com.jeopardy.flink.sink;

import com.jeopardy.flink.model.EntityMutation;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the real PostgreSQL upsert SQL through a Flink job against a database migrated by the API's Flyway
 * migrations. Skipped unless JEOPARDY_TEST_PG_URL is set (e.g. jdbc:postgresql://localhost:5432/jeopardy);
 * user/password default to jeopardy/jeopardy.
 */
class BatchedPostgresSinkIntegrationTest {

    private static final String URL = System.getenv("JEOPARDY_TEST_PG_URL");
    private static final String USER = System.getenv().getOrDefault("JEOPARDY_TEST_PG_USER", "jeopardy");
    private static final String PASSWORD = System.getenv().getOrDefault("JEOPARDY_TEST_PG_PASSWORD", "jeopardy");

    @Test
    void upsertWritesJourneyRoleAndAnchorAndUpdatesWhenParentLinkIsDiscovered() throws Exception {
        Assumptions.assumeTrue(URL != null && !URL.isBlank(), "JEOPARDY_TEST_PG_URL not set");
        long t0 = System.currentTimeMillis() - 60_000L;
        cleanup();
        try {
            // First event: companion not yet linked to its parent; later event discovers the link.
            EntityMutation first = mutation("TEST-SINK-INS-1", t0, t0 + 1_000, "COMPANION", null);
            EntityMutation linked = mutation("TEST-SINK-INS-1", t0, t0 + 2_000, "COMPANION", "TEST-SINK-ORD-1");
            EntityMutation customer = mutation("TEST-SINK-ORD-1", t0, t0 + 1_000, "CUSTOMER", "TEST-SINK-ORD-1");
            customer.setJourneyRole(null); // sink must default to CUSTOMER

            StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
            env.setParallelism(1);
            env.fromCollection(List.of(first, linked, customer))
                    .addSink(new BatchedPostgresSink(URL, USER, PASSWORD).withRetryBackoffMs(10L));
            env.execute("BatchedPostgresSinkIntegrationTest");

            try (Connection c = DriverManager.getConnection(URL, USER, PASSWORD);
                 PreparedStatement ps = c.prepareStatement(
                         "SELECT entity_key, journey_role, anchor_order_id FROM tracked_entities "
                                 + "WHERE entity_key LIKE 'TEST-SINK-%' ORDER BY entity_key")) {
                ResultSet rs = ps.executeQuery();
                assertTrue(rs.next());
                assertEquals("TEST-SINK-INS-1", rs.getString(1));
                assertEquals("COMPANION", rs.getString(2));
                assertEquals("TEST-SINK-ORD-1", rs.getString(3), "Anchor discovered later must be written");
                assertTrue(rs.next());
                assertEquals("TEST-SINK-ORD-1", rs.getString(1));
                assertEquals("CUSTOMER", rs.getString(2));
                assertTrue(!rs.next());
            }
        } finally {
            cleanup();
        }
    }

    @Test
    void companionWithUnknownParentKeepsNullAnchor() throws Exception {
        Assumptions.assumeTrue(URL != null && !URL.isBlank(), "JEOPARDY_TEST_PG_URL not set");
        long t0 = System.currentTimeMillis() - 60_000L;
        cleanup();
        try {
            StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
            env.setParallelism(1);
            env.fromCollection(List.of(mutation("TEST-SINK-TRD-9", t0, t0 + 1_000, "COMPANION", null)))
                    .addSink(new BatchedPostgresSink(URL, USER, PASSWORD).withRetryBackoffMs(10L));
            env.execute("BatchedPostgresSinkIntegrationTest-null-anchor");

            try (Connection c = DriverManager.getConnection(URL, USER, PASSWORD);
                 PreparedStatement ps = c.prepareStatement(
                         "SELECT journey_role, anchor_order_id FROM tracked_entities WHERE entity_key = 'TEST-SINK-TRD-9'")) {
                ResultSet rs = ps.executeQuery();
                assertTrue(rs.next());
                assertEquals("COMPANION", rs.getString(1));
                assertNull(rs.getString(2));
            }
        } finally {
            cleanup();
        }
    }

    private static EntityMutation mutation(String key, long createdMs, long eventMs, String role, String anchor) {
        EntityMutation m = new EntityMutation();
        m.setEntityKey(key);
        m.setCreatedAtMs(createdMs);
        m.setLastEventTimeMs(eventMs);
        m.setEntityLevel("ORDER");
        m.setOrderFamily("TEST");
        m.setOrderType("TEST_TYPE");
        m.setEntityStatus("IN_PROGRESS");
        m.setJeopardySeverity("NONE");
        m.setAttributes(new HashMap<>());
        m.setJourneyRole(role);
        m.setAnchorOrderId(anchor);
        return m;
    }

    private static void cleanup() throws Exception {
        try (Connection c = DriverManager.getConnection(URL, USER, PASSWORD)) {
            c.createStatement().executeUpdate("DELETE FROM tracked_entities WHERE entity_key LIKE 'TEST-SINK-%'");
        }
    }
}
