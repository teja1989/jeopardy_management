package com.jeopardy.console.common;

import com.jeopardy.engine.store.SchemaManager;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** MongoDB for the console; the schema (collections, indexes, validators) is applied on start (FR-040). */
@Configuration(proxyBeanMethods = false)
public class MongoConfiguration {

    @Bean(destroyMethod = "close")
    MongoClient mongoClient(@Value("${jeopardy.console.mongo.uri}") String uri) {
        return MongoClients.create(uri);
    }

    @Bean
    MongoDatabase mongoDatabase(MongoClient client, @Value("${jeopardy.console.mongo.database:jeopardy}") String name) {
        MongoDatabase db = client.getDatabase(name);
        new SchemaManager().apply(db);
        return db;
    }
}
