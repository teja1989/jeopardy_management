package com.jeopardy.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jeopardy.console.alerts.AlertConsumer;
import com.jeopardy.console.alerts.AlertRoutingService;
import com.jeopardy.console.auth.Role;
import com.jeopardy.console.auth.SessionToken;
import com.jeopardy.console.common.ConsoleKafka;
import com.jeopardy.engine.core.engine.EngineFixtures;
import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.CanonicalEventCodec;
import com.jeopardy.engine.store.ConfigStore;
import com.jeopardy.engineapp.EngineRuntime;
import com.jeopardy.engineapp.config.EngineProperties;
import com.jeopardy.engineapp.ops.EngineMetrics;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.sun.net.httpserver.HttpServer;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MongoDBContainer;
import org.testcontainers.kafka.KafkaContainer;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The console on real MongoDB 6.0 and Kafka, with the real journey engine writing what it reads (spec 005, batch A).
 * Sessions are minted with the console's own signer, one per role, exactly as the Azure AD success handler does.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ConsoleIntegrationTest {

    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:6.0");
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.8.1");
    static final String DB = "console_it";
    static final String JOURNEY_TOPIC = "jeopardy.journey-events.v1.cit";
    static final String NOTIFICATIONS = "jeopardy.notifications.v1.cit";
    static final String BUNDLE = EngineFixtures.buildTestBundle(1, "Identity & Device Fraud Check", "3m", "10m", "2h", "3m", "10m", "12h");
    static final ObjectMapper JSON = new ObjectMapper();
    static final AtomicInteger WEBHOOK_HITS = new AtomicInteger();
    static final List<String> WEBHOOK_BODIES = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    static HttpServer webhook;
    static EngineRuntime engine;
    static MongoClient mongo;

    static {
        Stream.of(MONGO, KAFKA).parallel().forEach(GenericContainer::start);
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(JOURNEY_TOPIC, 3, (short) 1), new NewTopic(NOTIFICATIONS, 3, (short) 1)))
                    .all().get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        try {
            webhook = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            webhook.createContext("/hook", ex -> {
                WEBHOOK_BODIES.add(new String(ex.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                WEBHOOK_HITS.incrementAndGet();
                ex.sendResponseHeaders(200, -1);
                ex.close();
            });
            webhook.start();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("jeopardy.console.mongo.uri", MONGO::getReplicaSetUrl);
        r.add("jeopardy.console.mongo.database", () -> DB);
        r.add("jeopardy.console.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        r.add("jeopardy.console.kafka.notifications-topic", () -> NOTIFICATIONS);
        r.add("jeopardy.console.auth.session-secret", () -> "integration-test-session-secret-0123456789");
        r.add("jeopardy.console.auth.cookie-secure", () -> "false");
        r.add("jeopardy.console.alerts.channel-key", () -> "integration-test-channel-key-0123456789");
        r.add("jeopardy.console.alerts.allowed-hosts", () -> "localhost");
        r.add("jeopardy.incidents.enabled", () -> "false"); // the test runs the scan itself
        r.add("jeopardy.anomalies.enabled", () -> "false");
    }

    @LocalServerPort
    int port;
    @Autowired
    SessionToken tokens;
    @Autowired
    ConsoleKafka kafka;
    @Autowired
    AlertRoutingService alertRouting;
    final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void engineWritesJourneys() {
        mongo = MongoClients.create(MONGO.getReplicaSetUrl());
        MongoDatabase db = mongo.getDatabase(DB);
        new com.jeopardy.engine.store.SchemaManager().apply(db);
        new ConfigStore(db).publish(1, BUNDLE, "test", new Date());
        db.getCollection("teams").insertMany(List.of(new Document("_id", "PAYMENTS_L3").append("displayName", "Payments L3")
                .append("active", true), new Document("_id", "BILLING_OPS_L1").append("displayName", "Billing L1").append("active", true)));
        db.getCollection("routing_rules").insertOne(new Document("_id", 1L).append("templateId", "TMPL_PAYMENT_AUTH")
                .append("errorCode", "PAY_GATEWAY_504").append("teamId", "PAYMENTS_L3"));

        engine = new EngineRuntime(new EngineProperties("eng-cit", new EngineProperties.Mongo(MONGO.getReplicaSetUrl(), DB),
                new EngineProperties.Kafka(KAFKA.getBootstrapServers(), "jeopardy-engine-cit", JOURNEY_TOPIC, NOTIFICATIONS,
                        Duration.ofSeconds(30)), 2, 200,
                new EngineProperties.Watermark(Duration.ofMinutes(2), Duration.ofMinutes(5), Duration.ofSeconds(1)),
                new EngineProperties.Timers(Duration.ofMillis(500), Duration.ofSeconds(30), 200), Duration.ofMinutes(30),
                new EngineProperties.Relay(Duration.ofMillis(100), Duration.ofSeconds(30), 500),
                new EngineProperties.Retry(Duration.ofSeconds(1), Duration.ofSeconds(30), 100, Duration.ofHours(1)),
                new EngineProperties.Routing("UNASSIGNED", Duration.ofSeconds(1)), EngineProperties.Analytics.rowsOnly(false),
                new EngineProperties.Actuator("ops", "x"), Duration.ofSeconds(1)), new Properties(), EngineMetrics.noop(),
                Clock.systemUTC());
        engine.start();
        long t = System.currentTimeMillis() - 600_000;
        send("ORD-C1", ev("ORD-C1:ITM-1", "domain.order.events", "ORDER_SUBMITTED", t, "C1#0"));
        send("ORD-C1", ev("ORD-C1:ITM-1", "domain.payment.events", "PAYMENT_AUTH_STARTED", t + 1_000, "C1#1"));
        CanonicalEvent f = EngineFixtures.falloutEvent("ORD-C1:ITM-1", "FLT-C1", "FALLOUT_OPENED", "OPEN", "TMPL_PAYMENT_AUTH",
                "PAY_GATEWAY_504", "BILLING_OPS_L2", null, t + 5_000);
        f.setEventId("C1#2");
        send("ORD-C1", f);
        await(() -> db.getCollection("fallouts").countDocuments() == 1, "the engine stored the fallout");
    }

    @AfterAll
    static void stop() {
        if (engine != null) {
            engine.close();
        }
        webhook.stop(0);
        mongo.close();
    }

    static CanonicalEvent ev(String key, String topic, String type, long time, String id) {
        CanonicalEvent e = EngineFixtures.domainEvent(key, topic, type, "SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", time);
        e.setEventId(id);
        return e;
    }

    static void send(String journeyKey, CanonicalEvent e) {
        produce(JOURNEY_TOPIC, journeyKey, CanonicalEventCodec.toJson(e));
    }

    static void produce(String topic, String key, String value) {
        Properties p = new Properties();
        p.put("bootstrap.servers", KAFKA.getBootstrapServers());
        p.put("key.serializer", StringSerializer.class.getName());
        p.put("value.serializer", StringSerializer.class.getName());
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(p)) {
            producer.send(new ProducerRecord<>(topic, key, value)).get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ HTTP helpers

    String cookie(Role role) {
        return SessionToken.COOKIE + "=" + tokens.issue(tokens.principal("oid-" + role, role.name() + " user",
                role.name().toLowerCase() + "@example.com", role, "azure-ad"));
    }

    HttpResponse<String> get(String path, Role role) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
        if (role != null) {
            b.header("Cookie", cookie(role));
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> write(String method, String path, Role role, String body, String origin) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json");
        if (origin != null) {
            b.header("Origin", origin);
        }
        if (role != null) {
            b.header("Cookie", cookie(role));
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> write(String method, String path, Role role, String body) throws Exception {
        return write(method, path, role, body, "http://localhost:" + port);
    }

    static void await(BooleanSupplier c, String what) {
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            if (c.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        throw new AssertionError("timed out waiting for: " + what);
    }

    // ------------------------------------------------------------------ tests

    @Test
    @Order(1)
    @DisplayName("005/SC-001 journeys written by the engine are found, shown and worked in the console (005/FR-010, 005/FR-011, 005/FR-012, 005/FR-013, 005/FR-014, 005/FR-020, 005/FR-021, 005/FR-040)")
    void journeysAndFalloutsAreServed() throws Exception {
        HttpResponse<String> q = get("/api/v1/journeys?q=ORD-C1", Role.READ);
        JsonNode queue = JSON.readTree(q.body());
        assertThat(queue.path("totalCount").asLong()).as(q.body() + " views=" + mongo.getDatabase(DB)
                .getCollection("entity_views").find().into(new java.util.ArrayList<>())).isEqualTo(1);
        assertThat(queue.path("items").get(0).path("entityKey").asText()).isEqualTo("ORD-C1:ITM-1");
        assertThat(JSON.readTree(get("/api/v1/journeys?status=ATTENTION", Role.READ).body()).path("totalCount").asLong())
                .as("an active fallout needs attention").isEqualTo(1);
        assertThat(JSON.readTree(get("/api/v1/journeys?milestone=TMPL_PAYMENT_AUTH&milestoneStatus=ACTIVE", Role.READ).body())
                .path("items").get(0).path("matchedMilestone").path("templateId").asText()).isEqualTo("TMPL_PAYMENT_AUTH");

        JsonNode journey = JSON.readTree(get("/api/v1/journeys/ORD-C1:ITM-1", Role.READ).body());
        assertThat(journey.path("anchorOrderId").asText()).isEqualTo("ORD-C1");
        assertThat(journey.path("members").size()).isPositive();

        JsonNode timeline = JSON.readTree(get("/api/v1/journeys/ORD-C1:ITM-1?view=timeline", Role.READ).body());
        assertThat(timeline.path("milestones").size()).isPositive();
        assertThat(timeline.path("fallouts").get(0).path("assignedGroup").asText()).isEqualTo("PAYMENTS_L3");
        assertThat(timeline.path("rawEvents").size()).as("canonical events from journey_events").isEqualTo(3);

        assertThat(JSON.readTree(get("/api/v1/customers/CUST-4421", Role.READ).body()).path("totalOrders").asInt()).isEqualTo(1);
        assertThat(JSON.readTree(get("/api/v1/journeys/histogram", Role.READ).body()).path("totalOrders").asLong()).isEqualTo(1);

        JsonNode fallouts = JSON.readTree(get("/api/v1/fallouts", Role.READ).body());
        JsonNode item = fallouts.path("items").get(0);
        assertThat(item.path("falloutId").asText()).isEqualTo("FLT-C1");
        assertThat(item.path("assignedQueue").asText()).isEqualTo("PAYMENTS_L3");
        assertThat(item.path("assignmentSource").asText()).isEqualTo("RULE");
        assertThat(fallouts.path("queueStats").toString()).contains("BILLING_OPS_L1").contains("PAYMENTS_L3");
        assertThat(JSON.readTree(get("/api/v1/fallouts/FLT-C1", Role.READ).body()).path("teamId").asText()).isEqualTo("PAYMENTS_L3");
    }

    @Test
    @Order(2)
    @DisplayName("005/SC-002 READ views only, WRITE moves fallouts, ADMIN alone changes routing and sees users; cross-site and anonymous calls refused (005/FR-002, 005/FR-003, 005/FR-004, 005/FR-005, 005/FR-022, 005/FR-023)")
    void rolesAreEnforced() throws Exception {
        assertThat(get("/api/v1/fallouts", null).statusCode()).isEqualTo(401);
        String move = "{\"teamId\":\"BILLING_OPS_L1\",\"reason\":\"customer escalation\"}";
        assertThat(write("POST", "/api/v1/fallouts/FLT-C1/move", Role.READ, move).statusCode()).isEqualTo(403);
        assertThat(write("POST", "/api/v1/fallouts/FLT-C1/move", Role.ADMIN, move, "https://evil.example").statusCode())
                .as("cross-site write").isEqualTo(403);
        assertThat(write("POST", "/api/v1/fallouts/FLT-C1/move", Role.ADMIN, move, null).statusCode())
                .as("no Origin or Referer").isEqualTo(403);

        HttpResponse<String> moved = write("POST", "/api/v1/fallouts/FLT-C1/move", Role.WRITE, move);
        assertThat(moved.statusCode()).isEqualTo(200);
        JsonNode a = JSON.readTree(moved.body());
        assertThat(a.path("teamId").asText()).isEqualTo("BILLING_OPS_L1");
        assertThat(a.path("source").asText()).isEqualTo("MANUAL");
        assertThat(a.path("history").get(0).path("actor").asText()).isEqualTo("write@example.com");

        // Flowable resolves it later: status follows the engine, the console's move stays (004/FR-022).
        CanonicalEvent resolved = EngineFixtures.falloutEvent("ORD-C1:ITM-1", "FLT-C1", "FALLOUT_RESOLVED", "RESOLVED",
                "TMPL_PAYMENT_AUTH", "PAY_GATEWAY_504", "BILLING_OPS_L2", "RETRY_SUCCEEDED", System.currentTimeMillis() - 60_000);
        resolved.setEventId("C1#3");
        send("ORD-C1", resolved);
        MongoDatabase db = mongo.getDatabase(DB);
        await(() -> "RESOLVED".equals(db.getCollection("fallouts").find(new Document("falloutId", "FLT-C1")).first()
                .getString("status")), "fallout resolved by the engine");
        assertThat(db.getCollection("fallouts").find(new Document("falloutId", "FLT-C1")).first().getString("team"))
                .isEqualTo("BILLING_OPS_L1");

        String team = "{\"displayName\":\"Partner Ops\",\"active\":true}";
        assertThat(write("PUT", "/api/v1/teams/PARTNER_OPS", Role.WRITE, team).statusCode()).isEqualTo(403);
        assertThat(write("PUT", "/api/v1/teams/PARTNER_OPS", Role.ADMIN, team).statusCode()).isEqualTo(200);
        assertThat(get("/api/v1/teams", Role.READ).body()).contains("PARTNER_OPS");
        assertThat(get("/api/v1/routing", Role.WRITE).statusCode()).isEqualTo(403);
        assertThat(JSON.readTree(get("/api/v1/routing", Role.ADMIN).body()).path("rules").get(0).path("teamId").asText())
                .isEqualTo("PAYMENTS_L3");
        String rule = "{\"templateId\":\"TMPL_PAYMENT_AUTH\",\"errorCode\":\"PAY_TIMEOUT\",\"teamId\":\"PARTNER_OPS\"}";
        HttpResponse<String> created = write("PUT", "/api/v1/routing/rules/new", Role.ADMIN, rule);
        assertThat(created.statusCode()).isEqualTo(200);
        long ruleId = JSON.readTree(created.body()).path("rule").path("ruleId").asLong();
        assertThat(db.getCollection("routing_rules").countDocuments(new Document("teamId", "PARTNER_OPS"))).isEqualTo(1);
        assertThat(write("DELETE", "/api/v1/routing/rules/" + ruleId, Role.ADMIN, null).statusCode()).isEqualTo(200);

        assertThat(get("/api/v1/admin/users", Role.WRITE).statusCode()).isEqualTo(403);
        assertThat(write("POST", "/api/v1/auth/login", null, "{\"username\":\"admin\",\"password\":\"admin123\"}").statusCode())
                .as("local login outside the local profile").isEqualTo(403);
        db.getCollection("users").insertOne(new Document("_id", "oid-seen").append("name", "Seen User").append("email", "seen@example.com")
                .append("roles", List.of("WRITE")).append("firstLoginAt", new Date()).append("lastLoginAt", new Date()).append("loginCount", 3));
        JsonNode users = JSON.readTree(get("/api/v1/admin/users", Role.ADMIN).body());
        assertThat(users.path("sso").path("roleMapping").path("ADMIN").asText()).isEqualTo("Jeopardy.Admin");
        assertThat(users.path("sso").toString()).doesNotContain("secret");
        assertThat(users.path("users").get(0).path("email").asText()).isEqualTo("seen@example.com");
        JsonNode me = JSON.readTree(get("/api/v1/auth/me", Role.WRITE).body());
        assertThat(me.path("user").path("roles").toString()).contains("WRITE").doesNotContain("ADMIN");
        assertThat(me.path("features").toString()).contains("fallouts", "studio", "analytics", "incidents", "assistant");
    }

    @Test
    @Order(3)
    @DisplayName("005/SC-003 a paging alert reaches Teams exactly once with two consumers in the group; a live update never does; webhook stored encrypted (005/FR-030, 005/FR-031, 005/FR-032, 005/FR-033)")
    void alertsDeliveredOnce() throws Exception {
        String channel = "{\"name\":\"Ops\",\"webhookUrl\":\"http://localhost:" + webhook.getAddress().getPort() + "/hook\"}";
        HttpResponse<String> ch = write("PUT", "/api/v1/alerts/channels/ops", Role.ADMIN, channel);
        assertThat(ch.statusCode()).as(ch.body()).isEqualTo(200);
        assertThat(JSON.readTree(ch.body()).path("webhookUrl").asText()).endsWith("/****");
        assertThat(write("PUT", "/api/v1/alerts/channels/x", Role.ADMIN, "{\"webhookUrl\":\"https://10.0.0.1/x\"}").statusCode())
                .as("internal address refused").isEqualTo(400);
        assertThat(write("PUT", "/api/v1/alerts/rules/all", Role.ADMIN, "{\"name\":\"All\",\"channelIds\":[\"ops\"]}").statusCode())
                .isEqualTo(200);
        assertThat(write("PUT", "/api/v1/alerts/rules/all", Role.WRITE, "{}").statusCode()).isEqualTo(403);
        Document stored = mongo.getDatabase(DB).getCollection("notification_channels").find(new Document("_id", "ops")).first();
        assertThat(stored.toJson()).doesNotContain("localhost").doesNotContain("/hook");

        // A second consumer in the same group, as a second console instance would run.
        AlertConsumer second = new AlertConsumer(kafka, alertRouting, new ObjectMapper());
        second.start();
        try {
            Thread.sleep(3_000); // both members joined
            produce(NOTIFICATIONS, "ORD-C9:ITM-1", "{\"eventType\":\"JEOPARDY_ALERT\",\"entityKey\":\"ORD-C9:ITM-1\","
                    + "\"severity\":\"WARNING\",\"milestoneId\":\"S2\"}"); // a live update: never to Teams
            produce(NOTIFICATIONS, "ORD-C9:ITM-1", "{\"eventType\":\"JEOPARDY_ALERT\",\"opsAlert\":true,\"caseId\":\"CASE-9\","
                    + "\"entityKey\":\"ORD-C9:ITM-1\",\"severity\":\"BREACHED\",\"milestoneId\":\"S2\",\"templateId\":\"TMPL_PAYMENT_AUTH\"}");
            await(() -> WEBHOOK_HITS.get() >= 1, "the alert delivered");
            Thread.sleep(3_000); // time for a duplicate to show up, if any
            assertThat(WEBHOOK_HITS.get()).isEqualTo(1);
            assertThat(mongo.getDatabase(DB).getCollection("alert_deliveries").countDocuments(new Document("status", "SENT")))
                    .isEqualTo(1);
        } finally {
            second.stop();
        }
        assertThat(JSON.readTree(get("/api/v1/alerts/deliveries", Role.ADMIN).body()).get(0).path("entityKey").asText())
                .isEqualTo("ORD-C9:ITM-1");
    }

    @Test
    @Order(4)
    @DisplayName("005/FR-060 Workflow Studio: seeded from the latest publication, ADMIN saves a new version and publishes it audited, other roles refused, YAML export (005/FR-061)")
    void workflowStudio() throws Exception {
        await(() -> mongo.getDatabase(DB).getCollection("milestone_templates").countDocuments() > 0, "studio seeded");
        assertThat(get("/api/v1/admin/templates", Role.WRITE).statusCode()).isEqualTo(403);
        JsonNode templates = JSON.readTree(get("/api/v1/admin/templates", Role.ADMIN).body());
        JsonNode t = templates.get(0);
        String body = JSON.createObjectNode().put("templateId", t.path("templateId").asText())
                .put("defaultDisplayName", "Edited in studio").put("domain", t.path("domain").asText("ORDER"))
                .put("createdBy", "someone-else").set("definition", t.path("definition")).toString();
        HttpResponse<String> saved = write("POST", "/api/v1/admin/templates", Role.ADMIN, body);
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(201);
        JsonNode v = JSON.readTree(saved.body());
        assertThat(v.path("version").asInt()).isEqualTo(t.path("version").asInt() + 1);
        assertThat(v.path("createdBy").asText()).as("attributed to the signed-in user, not the body").isEqualTo("admin@example.com");

        assertThat(write("POST", "/api/v1/admin/configs/publish", Role.WRITE, null).statusCode()).isEqualTo(403);
        HttpResponse<String> pub = write("POST", "/api/v1/admin/configs/publish", Role.ADMIN, null);
        assertThat(pub.statusCode()).as(pub.body()).isEqualTo(200);
        assertThat(JSON.readTree(pub.body()).path("bundleVersion").asInt()).isEqualTo(2);
        Document latest = mongo.getDatabase(DB).getCollection("config_publications").find(new Document("bundleVersion", 2)).first();
        assertThat(latest.getString("publishedBy")).isEqualTo("admin@example.com");
        assertThat(latest.get("audit", Document.class).getString("source")).isEqualTo("console");
        assertThat(latest.getString("bundleJson")).contains("Edited in studio");
        JsonNode again = JSON.readTree(write("POST", "/api/v1/admin/configs/publish", Role.ADMIN, null).body());
        assertThat(again.path("status").asText()).as("unchanged config is not republished").isEqualTo("UNCHANGED");
        assertThat(mongo.getDatabase(DB).getCollection("config_publications").countDocuments()).isEqualTo(2);

        HttpResponse<String> yaml = get("/api/v1/admin/configs/export", Role.ADMIN);
        assertThat(yaml.statusCode()).isEqualTo(200);
        assertThat(yaml.body()).contains("MongoDB is the working copy").contains("Edited in studio");
    }

    @Test
    @Order(5)
    @DisplayName("005/FR-064 incidents on MongoDB: a cluster opens one incident and one Teams card, suppresses its order alerts, WRITE acknowledges and resolves; 005/FR-065 the assistant reads it")
    void incidentsAndAssistant() throws Exception {
        MongoDatabase db = mongo.getDatabase(DB);
        Date now = new Date();
        for (int i = 1; i <= 4; i++) {
            db.getCollection("fallouts").insertOne(new Document("_id", "inc-f" + i).append("journeyKey", "ORD-I" + i)
                    .append("entityKey", "ORD-I" + i + ":ITM-1").append("status", "OPEN").append("openedAt", now)
                    .append("templateId", "TMPL_PORT_IN").append("errorCode", "ERR_DONOR_TIMEOUT").append("orderType", "SALES"));
        }
        assertThat(write("POST", "/api/v1/incidents/evaluate", Role.WRITE, null).statusCode()).isEqualTo(403);
        HttpResponse<String> first = write("POST", "/api/v1/incidents/evaluate", Role.ADMIN, null);
        JsonNode scan = JSON.readTree(first.body());
        assertThat(scan.path("newlyOpened").asInt()).as(first.statusCode() + " " + first.body()).isEqualTo(1);
        JsonNode again = JSON.readTree(write("POST", "/api/v1/incidents/evaluate", Role.ADMIN, null).body());
        assertThat(again.path("newlyOpened").asInt()).as("one active incident per pattern").isZero();
        assertThat(again.path("updatedExisting").asInt()).isEqualTo(1);
        // count only cards for this pattern: the live test engine may page an SLA alert for ORD-C1 at the same time
        await(() -> cards("ERR_DONOR_TIMEOUT") == 1, "one incident card");

        JsonNode incidents = JSON.readTree(get("/api/v1/incidents", Role.READ).body());
        assertThat(incidents).hasSize(1);
        String id = incidents.get(0).path("incidentId").asText();
        assertThat(incidents.get(0).path("impactedEntityCount").asInt()).isEqualTo(4);

        produce(NOTIFICATIONS, "ORD-I9:ITM-1", "{\"eventType\":\"JEOPARDY_ALERT\",\"opsAlert\":true,\"caseId\":\"CASE-I9\","
                + "\"entityKey\":\"ORD-I9:ITM-1\",\"severity\":\"BREACHED\",\"milestoneId\":\"S1\",\"templateId\":\"TMPL_PORT_IN\","
                + "\"errorCode\":\"ERR_DONOR_TIMEOUT\",\"orderType\":\"SALES\"}");
        await(() -> db.getCollection("alert_deliveries").countDocuments(new Document("status", "SUPPRESSED_INCIDENT")) == 1,
                "the order alert suppressed by the incident");
        assertThat(cards("ERR_DONOR_TIMEOUT")).as("the suppressed order alert sent nothing").isEqualTo(1);

        JsonNode assistant = JSON.readTree(write("POST", "/api/v1/assistant/action", Role.READ,
                "{\"userAction\":{\"name\":\"get_active_incidents\",\"context\":{}}}").body());
        assertThat(assistant.toString()).contains(id);
        assertThat(JSON.readTree(get("/api/v1/assistant/status", Role.READ).body()).path("configured").asBoolean())
                .as("no Azure OpenAI key here").isFalse();
        assertThat(write("POST", "/api/v1/incidents/simulate", Role.ADMIN, "{}").statusCode())
                .as("synthetic incidents are off outside local").isEqualTo(403);

        assertThat(write("POST", "/api/v1/incidents/" + id + "/acknowledge", Role.READ, null).statusCode()).isEqualTo(403);
        JsonNode ack = JSON.readTree(write("POST", "/api/v1/incidents/" + id + "/acknowledge", Role.WRITE, null).body());
        assertThat(ack.path("status").asText()).isEqualTo("ACKNOWLEDGED");
        assertThat(ack.path("acknowledgedBy").asText()).isEqualTo("write@example.com");
        assertThat(JSON.readTree(write("POST", "/api/v1/incidents/" + id + "/resolve", Role.WRITE, null).body())
                .path("status").asText()).isEqualTo("RESOLVED");
        assertThat(JSON.readTree(get("/api/v1/incidents", Role.READ).body())).isEmpty();
        assertThat(db.getCollection("incidents").find(new Document("_id", id)).first().containsKey("activeFingerprint")).isFalse();
    }

    @Test
    @Order(6)
    @DisplayName("005/SC-005 stuck, not-started and unworkflowed orders reach the Attention panel; a HIGH rule pages Teams once and resolves when cleared (005/FR-070, 005/FR-072, 005/FR-073, 005/FR-074)")
    void attentionAndAnomalies() throws Exception {
        MongoDatabase db = mongo.getDatabase(DB);
        // The test engine has idle partitions, so its global watermark may not exist yet; it only ever moves forward.
        db.getCollection("watermarks").updateOne(new Document("_id", "global|" + JOURNEY_TOPIC),
                new Document("$max", new Document("watermark", new Date(System.currentTimeMillis() - 120_000)))
                        .append("$set", new Document("updatedAt", new Date())), new com.mongodb.client.model.UpdateOptions().upsert(true));
        long wm = db.getCollection("watermarks").find(new Document("_id", "global|" + JOURNEY_TOPIC)).first().getDate("watermark").getTime();
        Date now = new Date();
        Date twoHoursAgo = new Date(now.getTime() - 7_200_000);
        // In progress since wm-3h, breach at wm-2h (SLA 1 h), silent since: stuck (grace 50% => wm-1.5h has passed)
        db.getCollection("entity_views").insertMany(List.of(
                new Document("_id", "ANOM-STUCK").append("journeyKey", "ANOM-STUCK").append("orderType", "ANOM_TEST")
                        .append("blueprintId", "bp").append("status", "IN_PROGRESS").append("createdAt", twoHoursAgo).append("updatedAt", now)
                        .append("lastEventTime", new Date(wm - 10_800_000))
                        .append("milestones", List.of(new Document("milestoneId", "S1").append("displayName", "Port-in").append("status", "IN_PROGRESS")
                                .append("startedAt", new Date(wm - 10_800_000)).append("slaBreachAt", new Date(wm - 7_200_000)))),
                // breached only 10 minutes ago on a 1 h SLA: not yet "silent"
                new Document("_id", "ANOM-RECENT").append("journeyKey", "ANOM-RECENT").append("orderType", "OTHER").append("blueprintId", "bp")
                        .append("createdAt", twoHoursAgo).append("updatedAt", now).append("lastEventTime", new Date(wm - 4_200_000))
                        .append("milestones", List.of(new Document("milestoneId", "S1").append("status", "BREACHED")
                                .append("startedAt", new Date(wm - 4_200_000)).append("slaBreachAt", new Date(wm - 600_000)))),
                new Document("_id", "ANOM-NOSTART").append("journeyKey", "ANOM-NOSTART").append("orderType", "ANOM_TEST").append("blueprintId", "bp")
                        .append("createdAt", twoHoursAgo).append("updatedAt", now)
                        .append("milestones", List.of(new Document("milestoneId", "S1").append("status", "PENDING"))),
                new Document("_id", "ANOM-NOWF").append("journeyKey", "ANOM-NOWF").append("orderType", "ANOM_TEST")
                        .append("createdAt", twoHoursAgo).append("updatedAt", now),
                // 003/FR-018: same as ANOM-STUCK, but an untracked task ran after the breach: busy, not stuck
                new Document("_id", "ANOM-BUSY").append("journeyKey", "ANOM-BUSY").append("orderType", "OTHER")
                        .append("blueprintId", "bp").append("status", "IN_PROGRESS").append("createdAt", twoHoursAgo).append("updatedAt", now)
                        .append("lastEventTime", new Date(wm - 10_800_000))
                        .append("milestones", List.of(new Document("milestoneId", "S1").append("displayName", "Port-in").append("status", "IN_PROGRESS")
                                .append("startedAt", new Date(wm - 10_800_000)).append("slaBreachAt", new Date(wm - 7_200_000))))));
        new com.jeopardy.engine.store.engine.ActivityStore(db).recordAll(List.of(
                new com.jeopardy.engine.store.engine.ActivityStore.Seen("ANOM-BUSY", "ANOM-BUSY", wm - 3_600_000)));

        // ADMIN adds a custom rule; bad input and other roles are refused
        assertThat(write("PUT", "/api/v1/admin/anomaly-rules/anom-test", Role.WRITE, "{}").statusCode()).isEqualTo(403);
        assertThat(write("PUT", "/api/v1/admin/anomaly-rules/anom-test", Role.ADMIN,
                "{\"name\":\"x\",\"highAt\":1,\"filter\":{\"$where\":\"1\"}}").statusCode()).as("unknown filter field").isEqualTo(400);
        HttpResponse<String> rule = write("PUT", "/api/v1/admin/anomaly-rules/anom-test", Role.ADMIN,
                "{\"name\":\"ANOM_TEST orders open\",\"highAt\":1,\"filter\":{\"orderType\":\"ANOM_TEST\"}}");
        assertThat(rule.statusCode()).as(rule.body()).isEqualTo(200);
        assertThat(JSON.readTree(rule.body()).path("enabled").asBoolean()).as("enabled unless said otherwise").isTrue();
        assertThat(db.getCollection("anomaly_rule_history").countDocuments(new Document("ruleId", "anom-test"))).isEqualTo(1);

        JsonNode scan = JSON.readTree(write("POST", "/api/v1/anomalies/scan", Role.ADMIN, null).body());
        assertThat(scan.path("errors")).isEmpty();
        assertThat(scan.path("paged").asInt()).as("only the HIGH custom rule pages").isEqualTo(1);
        // count only this rule's cards: the live test engine may page an SLA alert for ORD-C1 at the same time
        await(() -> cards("ANOM_TEST orders open") == 1, "one anomaly card");

        JsonNode attention = JSON.readTree(get("/api/v1/attention", Role.READ).body());
        java.util.Map<String, JsonNode> byRule = new java.util.HashMap<>();
        attention.path("anomalies").forEach(a -> byRule.put(a.path("ruleId").asText(), a));
        assertThat(byRule.get("stuck-in-milestone").path("subjects").toString()).contains("ANOM-STUCK").doesNotContain("ANOM-RECENT")
                .as("untracked activity after the breach: not stuck (003/FR-018)").doesNotContain("ANOM-BUSY");
        assertThat(byRule.get("not-started").path("subjects").toString()).contains("ANOM-NOSTART");
        assertThat(byRule).as("a configuration gap is for admins, not on the users' Overview (005/FR-078)").doesNotContainKey("no-workflow");
        JsonNode system = JSON.readTree(get("/api/v1/system-health", Role.ADMIN).body());
        assertThat(system.path("anomalies").toString()).contains("\"ruleId\":\"no-workflow\"").contains("ANOM-NOWF");
        assertThat(get("/api/v1/system-health", Role.WRITE).statusCode()).isEqualTo(403);
        assertThat(byRule.get("anom-test").path("severity").asText()).isEqualTo("HIGH");
        assertThat(byRule.get("anom-test").path("total").asInt()).isEqualTo(3);
        assertThat(attention.path("anomalies").get(0).path("severity").asText()).as("HIGH first").isEqualTo("HIGH");

        // still firing: updated, not paged again
        JsonNode again = JSON.readTree(write("POST", "/api/v1/anomalies/scan", Role.ADMIN, null).body());
        assertThat(again.path("paged").asInt()).isZero();
        assertThat(again.path("opened").asInt()).isZero();

        String id = byRule.get("anom-test").path("anomalyId").asText();
        assertThat(write("POST", "/api/v1/anomalies/" + id + "/acknowledge", Role.READ, null).statusCode()).isEqualTo(403);
        assertThat(JSON.readTree(write("POST", "/api/v1/anomalies/" + id + "/acknowledge", Role.WRITE, null).body())
                .path("acknowledgedBy").asText()).isEqualTo("write@example.com");

        // cleared: resolved, and the rule pages again only if it comes back
        db.getCollection("entity_views").deleteMany(new Document("_id", new Document("$regex", "^ANOM-")));
        JsonNode cleared = JSON.readTree(write("POST", "/api/v1/anomalies/scan", Role.ADMIN, null).body());
        assertThat(cleared.path("resolved").asInt()).isGreaterThanOrEqualTo(4);
        assertThat(JSON.readTree(get("/api/v1/attention", Role.READ).body()).path("anomalies").toString())
                .doesNotContain("anom-test").doesNotContain("stuck-in-milestone");
        assertThat(write("DELETE", "/api/v1/admin/anomaly-rules/stuck-in-milestone", Role.ADMIN, null).statusCode())
                .as("built-in rules are disabled, not deleted").isEqualTo(400);
    }

    @Test
    @Order(7)
    @DisplayName("005/FR-071 pipeline checks: engine lag, new dead letters, undelivered outbox rows and a silent live lane, on admin System health only; thresholds editable (005/FR-072, 005/FR-078)")
    void pipelineHealth() throws Exception {
        MongoDatabase db = mongo.getDatabase(DB);
        Date now = new Date();
        // a second journey topic whose watermark stalled 20 minutes ago: the engine is behind
        db.getCollection("watermarks").insertOne(new Document("_id", "global|jeopardy.stalled.cit")
                .append("watermark", new Date(now.getTime() - 1_200_000)).append("updatedAt", new Date(now.getTime() - 1_200_000)));
        db.getCollection("dead_letters").insertOne(new Document("_id", "pl-dl-1").append("laneId", "orders")
                .append("stage", "PARSE").append("reason", "Malformed JSON").append("status", "PARKED").append("createdAt", now));
        db.getCollection("outbox").insertOne(new Document("_id", "pl-ob-1").append("type", "NOTIFICATION").append("journeyKey", "X")
                .append("state", "PENDING").append("createdAt", new Date(now.getTime() - 1_800_000)));
        db.getCollection("topic_lanes").insertOne(new Document("_id", "pl-silent").append("topic", "domain.silent.events")
                .append("mode", "LIVE").append("enabled", true).append("consumers", 1).append("maxPollRecords", 100)
                .append("maxFetchBytes", 1_048_576).append("startFrom", "latest").append("revision", 1L)
                .append("updatedAt", new Date(now.getTime() - 7_200_000)));
        db.getCollection("lane_stats").insertOne(new Document("_id", "pl-silent").append("updatedAt", new Date(now.getTime() - 7_200_000)));

        write("POST", "/api/v1/anomalies/scan", Role.ADMIN, null);
        java.util.Map<String, JsonNode> byRule = new java.util.HashMap<>();
        JSON.readTree(get("/api/v1/system-health", Role.ADMIN).body()).path("anomalies").forEach(a -> byRule.put(a.path("ruleId").asText(), a));
        assertThat(byRule.get("engine-lag").path("severity").asText()).as("20 min behind").isEqualTo("HIGH");
        assertThat(JSON.readTree(get("/api/v1/attention", Role.READ).body()).path("anomalies").toString())
                .as("users never see pipeline checks (005/FR-078)").doesNotContain("engine-lag", "dead-letters", "outbox-backlog", "source-silent");
        String lagId = byRule.get("engine-lag").path("anomalyId").asText();
        assertThat(write("POST", "/api/v1/anomalies/" + lagId + "/acknowledge", Role.WRITE, null).statusCode())
                .as("only an admin acknowledges a system item").isEqualTo(403);
        assertThat(get("/api/v1/anomalies", Role.READ).statusCode()).isEqualTo(403);
        assertThat(byRule.get("dead-letters").path("subjects").toString()).contains("pl-dl-1");
        assertThat(byRule.get("outbox-backlog").path("subjects").toString()).contains("NOTIFICATION");
        assertThat(byRule.get("source-silent").path("subjects").toString()).contains("pl-silent");

        // ADMIN raises the lag thresholds: the same 20 minutes is now only a warning
        assertThat(write("PUT", "/api/v1/admin/anomaly-rules/engine-lag", Role.ADMIN,
                "{\"name\":\"Journey engine behind\",\"warnAt\":10,\"highAt\":60}").statusCode()).isEqualTo(200);
        write("POST", "/api/v1/anomalies/scan", Role.ADMIN, null);
        JsonNode lag = null;
        for (JsonNode a : JSON.readTree(get("/api/v1/system-health", Role.ADMIN).body()).path("anomalies")) {
            if (a.path("ruleId").asText().equals("engine-lag")) {
                lag = a;
            }
        }
        assertThat(lag.path("severity").asText()).isEqualTo("WARN");
        assertThat(JSON.readTree(get("/api/v1/admin/anomaly-rules", Role.ADMIN).body()).path("rules").toString())
                .contains("\"kind\":\"ENGINE_LAG\"").contains("\"warnAt\":10.0");
        db.getCollection("watermarks").deleteOne(new Document("_id", "global|jeopardy.stalled.cit"));
    }

    @Test
    @Order(8)
    @DisplayName("006/FR-001 replay from the console: admin only (006/FR-016): an admin starts a dry-run the engine runs and applies it, once, audited (006/FR-004, 006/FR-009, 006/FR-010, 006/FR-011)")
    void replayJobs() throws Exception {
        assertThat(write("POST", "/api/v1/replay-jobs", null, "{\"orders\":[\"ORD-C1\"]}").statusCode()).isEqualTo(401);
        // 006/FR-016: replay is an admin task, every action
        for (Role r : List.of(Role.READ, Role.WRITE)) {
            assertThat(write("POST", "/api/v1/replay-jobs", r, "{\"orders\":[\"ORD-C1\"]}").statusCode()).as(r + " create").isEqualTo(403);
            assertThat(get("/api/v1/replay-jobs", r).statusCode()).as(r + " list").isEqualTo(403);
        }
        assertThat(write("POST", "/api/v1/replay-jobs", Role.ADMIN, "{\"filter\":{\"$where\":\"1\"}}").statusCode())
                .as("unknown filter field").isEqualTo(400);
        assertThat(write("POST", "/api/v1/replay-jobs", Role.ADMIN, "{\"filter\":{\"createdFrom\":\"yesterday\"}}").statusCode())
                .as("bad date").isEqualTo(400);
        HttpResponse<String> created = write("POST", "/api/v1/replay-jobs", Role.ADMIN, "{\"orders\":[\"ORD-C1\"]}");
        assertThat(created.statusCode()).isEqualTo(201);
        String id = JSON.readTree(created.body()).path("jobId").asText();
        assertThat(JSON.readTree(created.body()).path("requestedBy").asText()).isEqualTo("admin@example.com");

        await(() -> status(id).equals("READY"), "the engine ran the dry-run");
        assertThat(get("/api/v1/replay-jobs/" + id + "/diffs", Role.READ).statusCode()).as("diffs show order data").isEqualTo(403);
        JsonNode job = JSON.readTree(get("/api/v1/replay-jobs/" + id, Role.ADMIN).body());
        assertThat(job.path("dryRun").path("journeys").asInt()).isEqualTo(1);
        assertThat(JSON.readTree(get("/api/v1/replay-jobs/" + id + "/diffs?changedOnly=false", Role.ADMIN).body()).get(0)
                .path("journeyKey").asText()).isEqualTo("ORD-C1");

        assertThat(write("POST", "/api/v1/replay-jobs/" + id + "/apply", Role.WRITE, null).statusCode()).isEqualTo(403);
        assertThat(write("POST", "/api/v1/replay-jobs/" + id + "/apply", Role.ADMIN, null).statusCode()).isEqualTo(200);
        assertThat(write("POST", "/api/v1/replay-jobs/" + id + "/apply", Role.ADMIN, null).statusCode())
                .as("approved once").isEqualTo(409);
        assertThat(write("POST", "/api/v1/replay-jobs/nope/apply", Role.ADMIN, null).statusCode()).isEqualTo(404);
        await(() -> status(id).equals("APPLIED"), "the engine applied it");
        job = JSON.readTree(get("/api/v1/replay-jobs/" + id, Role.ADMIN).body());
        assertThat(job.path("approvedBy").asText()).isEqualTo("admin@example.com");
        assertThat(get("/api/v1/replay-jobs", Role.ADMIN).body()).contains(id);
        assertThat(JSON.readTree(get("/api/v1/auth/me", Role.READ).body()).path("features").toString()).contains("replay");
    }

    static long cards(String text) {
        synchronized (WEBHOOK_BODIES) {
            return WEBHOOK_BODIES.stream().filter(b -> b.contains(text)).count();
        }
    }

    String status(String id) {
        try {
            return JSON.readTree(get("/api/v1/replay-jobs/" + id, Role.ADMIN).body()).path("status").asText();
        } catch (Exception e) {
            return "";
        }
    }

    @Test
    @Order(9)
    @DisplayName("006/FR-012 the order timeline lists events in event-time order with their effects and says why each milestone is where it is")
    void explainWhy() throws Exception {
        HttpResponse<String> r = get("/api/v1/journeys/ORD-C1/explain?entityKey=ORD-C1:ITM-1", Role.READ);
        assertThat(r.statusCode()).isEqualTo(200);
        JsonNode x = JSON.readTree(r.body());
        assertThat(x.path("workflow").asText()).startsWith("bp-");
        List<String> ids = new java.util.ArrayList<>();
        x.path("timeline").forEach(e -> ids.add(e.path("eventId").asText()));
        assertThat(ids).containsSubsequence("C1#0", "C1#1", "C1#2");
        JsonNode first = x.path("timeline").get(0);
        assertThat(first.path("effects").size()).as("the order submission started milestones").isPositive();
        java.util.Map<String, JsonNode> ms = new java.util.HashMap<>();
        x.path("milestones").forEach(m -> ms.put(m.path("milestoneId").asText(), m));
        assertThat(ms).isNotEmpty();
        assertThat(ms.values()).allMatch(m -> !m.path("why").asText().isBlank());
        assertThat(ms.values()).anyMatch(m -> m.path("why").asText().startsWith("Started by C1#") || m.path("why").asText().startsWith("Completed by C1#")
                || m.path("why").asText().startsWith("Breached"));
        assertThat(ms.values()).anyMatch(m -> m.path("slaSource").asText().startsWith("Static") || m.path("slaSource").asText().startsWith("Predicted"));

        assertThat(get("/api/v1/journeys/ORD-OTHER/explain?entityKey=ORD-C1:ITM-1", Role.READ).statusCode())
                .as("an entity is only explained inside its own journey").isEqualTo(404);
        assertThat(get("/api/v1/journeys/ORD-C1/explain?entityKey=ORD-C1:ITM-1", null).statusCode()).isEqualTo(401);
    }

    @Test
    @Order(10)
    @DisplayName("005/SC-006 breached-and-open and completed-late milestones each match their order filter; only the open one is in the live counts, by milestone, team and order type; the built-in rule pages at HIGH (005/FR-076, 005/FR-077)")
    void breachOutcomeViews() throws Exception {
        MongoDatabase db = mongo.getDatabase(DB);
        Date now = new Date();
        Date breachedAt = new Date(now.getTime() - 3_600_000);
        db.getCollection("routing_rules").insertOne(new Document("_id", 900L).append("templateId", "TMPL_SLA_A")
                .append("errorCode", "*").append("teamId", "PAYMENTS_L3"));
        db.getCollection("entity_views").insertMany(List.of(
                new Document("_id", "SLA-1").append("journeyKey", "SLA-1").append("orderType", "SLA_TEST")
                        .append("createdAt", now).append("updatedAt", now).append("breachedOpen", true).append("breachedLate", true)
                        .append("milestones", List.of(
                                new Document("milestoneId", "S1").append("templateId", "TMPL_SLA_A").append("displayName", "Port-in")
                                        .append("status", "BREACHED").append("slaOutcome", "BREACHED_OPEN")
                                        .append("slaBreachAt", breachedAt).append("breachedAt", breachedAt),
                                new Document("milestoneId", "S2").append("templateId", "TMPL_SLA_B").append("displayName", "Billing")
                                        .append("status", "COMPLETED").append("slaOutcome", "COMPLETED_LATE")
                                        .append("slaBreachAt", breachedAt).append("lateByMs", 120_000L))),
                new Document("_id", "SLA-2").append("journeyKey", "SLA-2").append("orderType", "SLA_TEST")
                        .append("createdAt", now).append("updatedAt", now).append("breachedOpen", false).append("breachedLate", true)
                        .append("milestones", List.of(
                                new Document("milestoneId", "S2").append("templateId", "TMPL_SLA_B").append("displayName", "Billing")
                                        .append("status", "COMPLETED").append("slaOutcome", "COMPLETED_LATE")
                                        .append("slaBreachAt", breachedAt).append("lateByMs", 300_000L)))));

        JsonNode open = JSON.readTree(get("/api/v1/journeys?orderType=SLA_TEST&milestoneStatus=BREACHED_OPEN", Role.READ).body());
        List<String> openKeys = new java.util.ArrayList<>();
        open.path("items").forEach(i -> openKeys.add(i.path("entityKey").asText()));
        assertThat(openKeys).containsExactly("SLA-1");
        assertThat(open.path("items").get(0).path("matchedMilestone").path("slaOutcome").asText()).isEqualTo("BREACHED_OPEN");

        JsonNode late = JSON.readTree(get("/api/v1/journeys?orderType=SLA_TEST&milestoneStatus=COMPLETED_LATE", Role.READ).body());
        List<String> lateKeys = new java.util.ArrayList<>();
        late.path("items").forEach(i -> lateKeys.add(i.path("entityKey").asText()));
        assertThat(lateKeys).containsExactlyInAnyOrder("SLA-1", "SLA-2");
        late.path("items").forEach(i -> assertThat(i.path("matchedMilestone").path("lateByMs").asLong()).isPositive());
        assertThat(get("/api/v1/journeys?milestoneStatus=SOMETIMES", Role.READ).statusCode()).isEqualTo(400);

        JsonNode counts = JSON.readTree(get("/api/v1/breaches/open", Role.READ).body());
        java.util.Map<String, JsonNode> byMs = new java.util.HashMap<>();
        counts.path("byMilestone").forEach(g -> byMs.put(g.path("key").asText(), g));
        assertThat(byMs.get("TMPL_SLA_A").path("count").asLong()).isEqualTo(1);
        assertThat(byMs.get("TMPL_SLA_A").path("label").asText()).isEqualTo("Port-in");
        assertThat(byMs).as("completed late is not open").doesNotContainKey("TMPL_SLA_B");
        java.util.Map<String, Long> byType = new java.util.HashMap<>();
        counts.path("byOrderType").forEach(g -> byType.put(g.path("key").asText(), g.path("count").asLong()));
        assertThat(byType.get("SLA_TEST")).isEqualTo(1L);
        List<String> teams = new java.util.ArrayList<>();
        counts.path("byTeam").forEach(g -> teams.add(g.path("key").asText()));
        assertThat(teams).as("routed by the template rule").contains("PAYMENTS_L3");
        assertThat(get("/api/v1/breaches/open", null).statusCode()).isEqualTo(401);

        // the built-in rule: HIGH at 1 for this test, so the one open breach pages
        assertThat(write("PUT", "/api/v1/admin/anomaly-rules/breached-open", Role.ADMIN,
                "{\"name\":\"Milestones breached and still open\",\"warnAt\":1,\"highAt\":1}").statusCode()).isEqualTo(200);
        assertThat(write("PUT", "/api/v1/admin/anomaly-rules/sla-custom", Role.ADMIN,
                "{\"name\":\"x\",\"highAt\":1,\"filter\":{\"slaOutcome\":\"MAYBE\"}}").statusCode()).isEqualTo(400);
        write("POST", "/api/v1/anomalies/scan", Role.ADMIN, null);
        JsonNode rule = null;
        for (JsonNode a : JSON.readTree(get("/api/v1/attention", Role.READ).body()).path("anomalies")) {
            if (a.path("ruleId").asText().equals("breached-open")) {
                rule = a;
            }
        }
        assertThat(rule).isNotNull();
        assertThat(rule.path("severity").asText()).isEqualTo("HIGH");
        assertThat(rule.path("subjects").toString()).contains("TMPL_SLA_A").contains("Port-in");
        await(() -> cards("Milestones breached and still open") == 1, "one Teams card for the rule");
    }

    @Test
    @Order(11)
    @DisplayName("005/FR-079, 005/FR-082 Overview tiles count customer orders, items as detail: every open order is in exactly one of On track, At risk, Breached (its worst record); fallouts are counted apart; Completed and SLA attainment over finished orders")
    void overviewTilesCountOrders() throws Exception {
        MongoDatabase db = mongo.getDatabase(DB);
        Date now = new Date();
        java.util.function.BiFunction<String, String, Document> view = (id, status) -> new Document("_id", id)
                .append("journeyKey", id.split(":")[0]).append("orderType", "KPI_TEST").append("journeyRole", "CUSTOMER")
                .append("entityLevel", id.contains(":") ? "ORDER_ITEM" : "ORDER").append("status", status)
                .append("createdAt", now).append("updatedAt", now).append("milestones", List.of());
        db.getCollection("entity_views").insertMany(List.of(
                // views without the stored health (written before 004/FR-049): the same rule from their status
                view.apply("KPI-A", "IN_PROGRESS"),
                view.apply("KPI-A:1", "BREACHED").append("breachedOpen", true).append("milestones", List.of(
                        new Document("milestoneId", "S4").append("status", "BREACHED").append("slaOutcome", "BREACHED_OPEN"))),
                view.apply("KPI-A:2", "JEOPARDY"),
                view.apply("KPI-A:3", "IN_PROGRESS").append("hasActiveFallout", true),
                view.apply("KPI-B", "JEOPARDY"),
                view.apply("KPI-C", "COMPLETED").append("closedAt", now),
                // views with the stored health
                view.apply("KPI-D", "IN_PROGRESS").append("health", "NOT_STARTED").append("orderHealth", "NOT_STARTED"),
                view.apply("KPI-E", "COMPLETED").append("closedAt", now).append("health", "COMPLETED").append("breachedLate", true)
                        .append("orderHealth", "COMPLETED"),
                view.apply("KPI-F", "IN_FALLOUT").append("health", "ON_TRACK").append("hasActiveFallout", true).append("orderHealth", "ON_TRACK"),
                // 004/FR-049 a missed SLA keeps a running order breached: G's item finished late, H (no stored
                // health) had a step finished late
                view.apply("KPI-G", "IN_PROGRESS").append("health", "ON_TRACK").append("orderHealth", "BREACHED"),
                view.apply("KPI-G:1", "COMPLETED").append("closedAt", now).append("health", "COMPLETED").append("breachedLate", true)
                        .append("orderHealth", "BREACHED"),
                view.apply("KPI-H", "IN_PROGRESS").append("breachedLate", true)));

        JsonNode k = JSON.readTree(get("/api/v1/overview/kpis?orderType=KPI_TEST", Role.READ).body());
        assertThat(k.path("inFlight").path("orders").asLong()).as("A, B, F, G and H; not started and completed are not in flight").isEqualTo(5);
        assertThat(k.path("inFlight").path("items").asLong()).isEqualTo(3);
        assertThat(k.path("breached").path("orders").asLong()).as("A: its worst record; G and H: an SLA already missed").isEqualTo(3);
        assertThat(k.path("breached").path("items").asLong()).as("A's open items: an order's items count with it").isEqualTo(3);
        assertThat(k.path("atRisk").path("orders").asLong()).as("B only: A is breached, never in two tiles").isEqualTo(1);
        assertThat(k.path("atRisk").path("items").asLong()).as("A:2 is at risk, but its order is in Breached").isZero();
        assertThat(k.path("onTrack").path("orders").asLong()).as("F: in fallout but within its deadlines").isEqualTo(1);
        assertThat(k.path("onTrack").path("items").asLong()).isZero();
        assertThat(k.path("onTrack").path("orders").asLong() + k.path("atRisk").path("orders").asLong()
                + k.path("breached").path("orders").asLong()).as("the three tiles add up to In flight").isEqualTo(5);
        assertThat(k.path("notStarted").path("orders").asLong()).isEqualTo(1);
        assertThat(k.path("breachedMilestones").asLong()).isEqualTo(1);
        assertThat(k.path("inFallout").path("orders").asLong()).as("A and F, whatever their health").isEqualTo(2);
        assertThat(k.path("inFallout").path("items").asLong()).isEqualTo(1);
        assertThat(k.path("completed").path("orders").asLong()).isEqualTo(2);
        assertThat(k.path("completedOnTime").asLong()).as("E had a milestone done late").isEqualTo(1);
        assertThat(k.path("slaAttainmentPct").asDouble()).isEqualTo(50.0);
        JsonNode q = JSON.readTree(get("/api/v1/journeys?orderType=KPI_TEST&status=ON_TRACK&limit=50", Role.READ).body());
        assertThat(q.path("items").findValuesAsText("entityKey")).as("health filter, stored or from status")
                .containsExactlyInAnyOrder("KPI-A", "KPI-A:3", "KPI-F");
        assertThat(q.path("items").findValuesAsText("health")).containsOnly("ON_TRACK");
        // 005/FR-082: the Breached tile opens whole orders: G (its own record on track, an item finished late) with
        // all its records, the same orders the tile counts
        JsonNode b = JSON.readTree(get("/api/v1/journeys?orderType=KPI_TEST&status=BREACHED&limit=50", Role.READ).body());
        assertThat(b.path("items").findValuesAsText("entityKey")).containsExactlyInAnyOrder("KPI-A:1", "KPI-G", "KPI-G:1", "KPI-H");
        assertThat(b.path("items").findValuesAsText("orderHealth")).containsOnly("BREACHED");
        JsonNode all = JSON.readTree(get("/api/v1/journeys?orderType=KPI_TEST&limit=50", Role.READ).body());
        java.util.Map<String, String> health = new java.util.HashMap<>();
        all.path("items").forEach(i -> health.put(i.path("entityKey").asText(), i.path("health").asText()));
        assertThat(health).containsEntry("KPI-H", "BREACHED").containsEntry("KPI-D", "NOT_STARTED").containsEntry("KPI-A:1", "BREACHED")
                .containsEntry("KPI-A:2", "AT_RISK").containsEntry("KPI-E", "COMPLETED");
        assertThat(get("/api/v1/overview/kpis?from=yesterday", Role.READ).statusCode()).isEqualTo(400);
        assertThat(get("/api/v1/overview/kpis", null).statusCode()).isEqualTo(401);
    }
}
