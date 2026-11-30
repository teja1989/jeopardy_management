package com.jeopardy.engineapp.consume;

import com.jeopardy.engine.core.engine.EngineFixtures;
import com.jeopardy.engine.store.ConfigStore;
import com.jeopardy.engine.store.SchemaManager;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MongoDBContainer;

import java.util.Date;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** 004/FR-052: config refresh reads only new publications, and catches one changed in place. */
class PublicationsIntegrationTest {

    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:6.0");
    static MongoClient client;
    static MongoDatabase db;

    @BeforeAll
    static void start() {
        MONGO.start();
        client = MongoClients.create(MONGO.getReplicaSetUrl());
        db = client.getDatabase("publications_it");
        new SchemaManager().apply(db);
    }

    @AfterAll
    static void stop() {
        client.close();
        MONGO.stop();
    }

    private static String bundle(int v) {
        return EngineFixtures.buildTestBundle(v, "Fraud v" + v, "3m", "10m", "2h", "3m", "10m", "12h");
    }

    @Test
    @DisplayName("004/FR-052 new publications are appended; an edit is found by the hourly check, a removal at once; either starts a new generation")
    void incrementalRefresh() {
        ConfigStore config = new ConfigStore(db);
        AtomicLong now = new AtomicLong(1_000_000L);
        Publications pubs = new Publications(config, now::get);
        config.publish(1, bundle(1), "admin", new Date(1));
        config.publish(2, bundle(2), "admin", new Date(2));

        pubs.refresh();
        assertThat(pubs.all()).extracting(ConfigStore.Publication::bundleVersion).containsExactly(1, 2);
        assertThat(pubs.snapshot().generation()).isZero();
        Publications.Snapshot before = pubs.snapshot();
        pubs.refresh();
        assertThat(pubs.snapshot()).as("nothing new: unchanged").isSameAs(before);

        config.publish(3, bundle(3), "admin", new Date(3));
        pubs.refresh();
        assertThat(pubs.all()).extracting(ConfigStore.Publication::bundleVersion).containsExactly(1, 2, 3);
        assertThat(pubs.snapshot().generation()).as("appending is not a change").isZero();

        // an edit in place is not visible to the cheap check, only to the hourly one
        db.getCollection(ConfigStore.COLLECTION).updateOne(new Document("bundleVersion", 2),
                new Document("$set", new Document("bundleJson", bundle(22))));
        pubs.refresh();
        assertThat(pubs.snapshot().generation()).isZero();
        now.addAndGet(Publications.FULL_CHECK_EVERY.toMillis());
        pubs.refresh();
        assertThat(pubs.snapshot().generation()).as("edited in place: the engines rebuild").isEqualTo(1);
        assertThat(pubs.all().get(1).bundleJson()).isEqualTo(bundle(22));

        // a removal makes the count not add up: found at once
        db.getCollection(ConfigStore.COLLECTION).deleteOne(new Document("bundleVersion", 1));
        pubs.refresh();
        assertThat(pubs.snapshot().generation()).isEqualTo(2);
        assertThat(pubs.all()).extracting(ConfigStore.Publication::bundleVersion).containsExactly(2, 3);
    }
}
