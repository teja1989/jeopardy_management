package com.jeopardy.engine.store;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.event.CommandListener;
import com.mongodb.event.ConnectionPoolListener;

/**
 * Builds the apps' MongoDB clients with the listeners that feed their metrics (spec 007, FR-005): command latency and
 * connection-pool waits are what a DBA and on-call look at first. Takes the driver's own listener types, so this
 * library needs no metrics dependency; each app passes Micrometer's.
 */
public final class MongoClientFactory {

    private MongoClientFactory() {
    }

    public static MongoClient create(String uri, CommandListener commands, ConnectionPoolListener pool) {
        MongoClientSettings.Builder b = MongoClientSettings.builder().applyConnectionString(new ConnectionString(uri));
        if (commands != null) {
            b.addCommandListener(commands);
        }
        if (pool != null) {
            b.applyToConnectionPoolSettings(p -> p.addConnectionPoolListener(pool));
        }
        return MongoClients.create(b.build());
    }
}
