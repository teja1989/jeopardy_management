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
                WEBHOOK_HITS.incrementAndGet();
                ex.getRequestBody().readAllBytes();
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
        int hitsBefore = WEBHOOK_HITS.get();
        assertThat(write("POST", "/api/v1/incidents/evaluate", Role.WRITE, null).statusCode()).isEqualTo(403);
        HttpResponse<String> first = write("POST", "/api/v1/incidents/evaluate", Role.ADMIN, null);
        JsonNode scan = JSON.readTree(first.body());
        assertThat(scan.path("newlyOpened").asInt()).as(first.statusCode() + " " + first.body()).isEqualTo(1);
        JsonNode again = JSON.readTree(write("POST", "/api/v1/incidents/evaluate", Role.ADMIN, null).body());
        assertThat(again.path("newlyOpened").asInt()).as("one active incident per pattern").isZero();
        assertThat(again.path("updatedExisting").asInt()).isEqualTo(1);
        await(() -> WEBHOOK_HITS.get() == hitsBefore + 1, "one incident card");

        JsonNode incidents = JSON.readTree(get("/api/v1/incidents", Role.READ).body());
        assertThat(incidents).hasSize(1);
        String id = incidents.get(0).path("incidentId").asText();
        assertThat(incidents.get(0).path("impactedEntityCount").asInt()).isEqualTo(4);

        produce(NOTIFICATIONS, "ORD-I9:ITM-1", "{\"eventType\":\"JEOPARDY_ALERT\",\"opsAlert\":true,\"caseId\":\"CASE-I9\","
                + "\"entityKey\":\"ORD-I9:ITM-1\",\"severity\":\"BREACHED\",\"milestoneId\":\"S1\",\"templateId\":\"TMPL_PORT_IN\","
                + "\"errorCode\":\"ERR_DONOR_TIMEOUT\",\"orderType\":\"SALES\"}");
        await(() -> db.getCollection("alert_deliveries").countDocuments(new Document("status", "SUPPRESSED_INCIDENT")) == 1,
                "the order alert suppressed by the incident");
        assertThat(WEBHOOK_HITS.get()).isEqualTo(hitsBefore + 1);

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
}
