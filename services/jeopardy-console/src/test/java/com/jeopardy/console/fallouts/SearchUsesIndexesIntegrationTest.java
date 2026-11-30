package com.jeopardy.console.fallouts;

import com.jeopardy.console.common.IndexedSearch;
import com.jeopardy.console.journeys.TrackerRepository;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MongoDBContainer;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 005/FR-083: the Orders search box and the fallout work queue search stay on indexes, whatever is typed, so they
 * still answer in milliseconds over 180 days of orders. Checked with MongoDB's own query plan on the real schema: a
 * COLLSCAN anywhere in the winning plan fails the test.
 */
class SearchUsesIndexesIntegrationTest {

    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:6.0");
    static MongoClient client;
    static MongoDatabase db;

    @BeforeAll
    static void start() {
        MONGO.start();
        client = MongoClients.create(MONGO.getReplicaSetUrl());
        db = client.getDatabase("search_it");
        new com.jeopardy.engine.store.SchemaManager().apply(db);
        Date now = new Date();
        List<Document> views = new ArrayList<>();
        List<Document> fallouts = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            String order = "ORD-" + (10_000 + i);
            views.add(new Document("_id", order).append("journeyKey", order).append("orderType", i % 2 == 0 ? "SALES_UPGRADE" : "CHANGE_ESIM")
                    .append("itemType", "ROOT_ORDER").append("customerId", "ACC-" + i).append("subscriberId", "SUB-" + i)
                    .append("status", "IN_PROGRESS").append("createdAt", now).append("updatedAt", now).append("lastEventTime", now));
            views.add(new Document("_id", order + ":L1").append("journeyKey", order).append("orderType", "SALES_UPGRADE")
                    .append("itemType", "HANDSET_SHIP_TO_HOME").append("customerId", "ACC-" + i).append("status", "IN_PROGRESS")
                    .append("createdAt", now).append("updatedAt", now).append("lastEventTime", now));
            fallouts.add(new Document("_id", order + "|" + order + ":L1|FLT-" + i).append("falloutId", "FLT-" + i)
                    .append("journeyKey", order).append("entityKey", order + ":L1").append("customerId", "ACC-" + i)
                    .append("errorCode", i % 3 == 0 ? "CARRIER_API_TIMEOUT" : "INVENTORY_LOCK_TIMEOUT").append("status", "OPEN")
                    .append("team", "FULFILLMENT_L2").append("openedAt", now).append("createdAt", now).append("updatedAt", now));
        }
        db.getCollection("entity_views").insertMany(views);
        db.getCollection("fallouts").insertMany(fallouts);
        IndexedSearch.clearCache();
    }

    @AfterAll
    static void stop() {
        client.close();
        MONGO.stop();
    }

    private static String plan(MongoCollection<Document> c, Bson filter, Bson sort) {
        return c.find(filter).sort(sort).limit(50).explain().toJson();
    }

    @Test
    @DisplayName("005/FR-083 Orders search: order, item, customer, subscriber and journey ids by prefix, types by word; never a collection scan")
    void ordersSearchUsesIndexes() {
        TrackerRepository repo = new TrackerRepository(db);
        MongoCollection<Document> views = db.getCollection("entity_views");
        for (String term : List.of("ORD-1001", "ord-1001", "ORD-10010:L1", "ACC-12", "SUB-3", "JRN-ORD-1002", "upgrade", "esim",
                "ship to home", "nothing-like-this")) {
            Bson f = repo.searchFilter(term);
            for (Bson sort : List.of(Sorts.descending("lastEventTime"), Sorts.descending("createdAt"))) {
                assertThat(plan(views, f, sort)).as(term + " " + sort).doesNotContain("COLLSCAN");
            }
        }
        // and they find what people type
        assertThat(views.countDocuments(repo.searchFilter("ord-10010"))).as("order and its item, any case").isEqualTo(2);
        assertThat(views.countDocuments(repo.searchFilter("JRN-ORD-10010"))).as("journey id is the order").isEqualTo(2);
        assertThat(views.countDocuments(repo.searchFilter("ACC-399"))).isEqualTo(2);
        assertThat(views.countDocuments(repo.searchFilter("esim"))).as("CHANGE_ESIM orders").isEqualTo(200);
        assertThat(views.countDocuments(repo.searchFilter("ship to home"))).as("HANDSET_SHIP_TO_HOME items").isEqualTo(400);
    }

    @Test
    @DisplayName("005/FR-083 work queue search: order, item, fallout id, customer and error code by prefix; never a collection scan")
    void falloutSearchUsesIndexes() {
        MongoCollection<Document> fallouts = db.getCollection("fallouts");
        for (String term : List.of("ORD-1001", "ord-10010:l1", "FLT-12", "flt-12", "ACC-7", "CARRIER", "carrier_api")) {
            FalloutWorkQueueRepository.Query q = new FalloutWorkQueueRepository.Query(FalloutWorkQueueService.StatusGroup.OPEN,
                    null, null, null, null, term, false, 50, 0);
            Bson f = FalloutWorkQueueRepository.filter(q, true);
            assertThat(plan(fallouts, f, Sorts.descending("openedAt"))).as(term).doesNotContain("COLLSCAN");
        }
        FalloutWorkQueueRepository.Query q = new FalloutWorkQueueRepository.Query(FalloutWorkQueueService.StatusGroup.ALL,
                null, null, null, null, "flt-123", false, 50, 0);
        assertThat(fallouts.countDocuments(FalloutWorkQueueRepository.filter(q, true))).as("FLT-123 by prefix, any case").isEqualTo(1);
        assertThat(fallouts.countDocuments(Filters.eq("falloutId", "FLT-123"))).isEqualTo(1);
    }

    @Test
    @DisplayName("005/FR-083 counts stop at 10,000 and pages stop 10,000 deep")
    void countsAndPagesAreCapped() {
        assertThat(IndexedSearch.capped(IndexedSearch.COUNT_CAP + 1L)).isTrue();
        assertThat(IndexedSearch.shown(IndexedSearch.COUNT_CAP + 1L)).isEqualTo(IndexedSearch.COUNT_CAP);
        assertThat(IndexedSearch.capped(IndexedSearch.COUNT_CAP)).isFalse();
        assertThat(IndexedSearch.offset(IndexedSearch.MAX_OFFSET)).isEqualTo(IndexedSearch.MAX_OFFSET);
        assertThatThrownBy(() -> IndexedSearch.offset(IndexedSearch.MAX_OFFSET + 1)).isInstanceOf(IllegalArgumentException.class);
        assertThat(IndexedSearch.count(db.getCollection("entity_views"), new Document())).isEqualTo(800);
    }
}
