package com.jeopardy.console.common;

import com.jeopardy.engine.store.SchemaManager;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** MongoDB for the console; the schema (collections, indexes, validators) is applied on start (FR-040). */
@Configuration(proxyBeanMethods = false)
public class MongoConfiguration {

    @Bean(destroyMethod = "close")
    MongoClient mongoClient(@Value("${jeopardy.console.mongo.uri}") String uri, io.micrometer.core.instrument.MeterRegistry registry) {
        // command latency and pool waits as metrics (spec 007, FR-005)
        return com.jeopardy.engine.store.MongoClientFactory.create(uri,
                new io.micrometer.core.instrument.binder.mongodb.MongoMetricsCommandListener(registry),
                new io.micrometer.core.instrument.binder.mongodb.MongoMetricsConnectionPoolListener(registry));
    }

    @Bean
    MongoDatabase mongoDatabase(MongoClient client, @Value("${jeopardy.console.mongo.database:jeopardy}") String name) {
        MongoDatabase db = client.getDatabase(name);
        new SchemaManager().apply(db);
        return db;
    }
}
