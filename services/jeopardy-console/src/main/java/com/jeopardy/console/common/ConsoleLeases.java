package com.jeopardy.console.common;

import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;

/** Scheduled scans that must run on one console instance at a time: an expiring lease in {@code console_leases}. */
@Component
public class ConsoleLeases {

    private final MongoCollection<Document> leases;

    public ConsoleLeases(MongoDatabase db) {
        this.leases = db.getCollection("console_leases");
    }

    public boolean tryLease(String name, String owner, Duration ttl, Instant now) {
        try {
            Document d = leases.findOneAndUpdate(
                    Filters.and(Filters.eq("_id", name), Filters.or(Filters.lt("until", Date.from(now)), Filters.eq("owner", owner))),
                    Updates.combine(Updates.set("owner", owner), Updates.set("until", Date.from(now.plus(ttl)))),
                    new FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER));
            return d != null && owner.equals(d.getString("owner"));
        } catch (MongoWriteException e) {
            if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                return false; // held by another instance
            }
            throw e;
        }
    }
}
