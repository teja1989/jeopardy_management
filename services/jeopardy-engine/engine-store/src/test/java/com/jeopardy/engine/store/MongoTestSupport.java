package com.jeopardy.engine.store;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.testcontainers.containers.MongoDBContainer;

import java.util.concurrent.atomic.AtomicInteger;

/** One MongoDB 6.0 replica set for the whole test run; every test gets its own fresh database. */
abstract class MongoTestSupport {

    static final MongoDBContainer MONGO = new MongoDBContainer("mongo:6.0");
    private static final AtomicInteger DB_SEQ = new AtomicInteger();

    static {
        MONGO.start();
    }

    MongoClient client;
    MongoDatabase db;

    @BeforeEach
    void freshDatabase() {
        client = MongoClients.create(MONGO.getReplicaSetUrl());
        db = client.getDatabase("store_test_" + DB_SEQ.incrementAndGet());
        new SchemaManager().apply(db);
    }

    @AfterEach
    void closeClient() {
        client.close();
    }
}
