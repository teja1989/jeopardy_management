package com.jeopardy.console.auth;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.UpdateOptions;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/** {@code users}: everyone who signed in, with the role they had at their last sign-in (spec 005, FR-005). */
@Component
public class UserStore {

    public record User(String subject, String name, String email, String role, List<String> appRoles, String provider,
                       Instant firstLoginAt, Instant lastLoginAt, long loginCount) {
    }

    private final MongoCollection<Document> users;

    public UserStore(MongoDatabase db) {
        this.users = db.getCollection("users");
    }

    public void signedIn(SessionToken.Principal p, List<String> appRoles) {
        Date now = new Date();
        users.updateOne(Filters.eq("_id", p.subject()), Updates.combine(
                Updates.setOnInsert("firstLoginAt", now),
                Updates.set("lastLoginAt", now),
                Updates.inc("loginCount", 1),
                Updates.set("name", p.name() == null ? "" : p.name()),
                Updates.set("email", p.email() == null ? "" : p.email()),
                Updates.set("roles", List.of(p.role().name())),
                Updates.set("appRoles", appRoles == null ? List.of() : appRoles),
                Updates.set("provider", p.provider())), new UpdateOptions().upsert(true));
    }

    public List<User> list(int limit) {
        List<User> out = new ArrayList<>();
        for (Document d : users.find().sort(Sorts.descending("lastLoginAt")).limit(Math.max(1, Math.min(limit, 1000)))) {
            List<String> roles = d.getList("roles", String.class, List.of());
            out.add(new User(d.getString("_id"), d.getString("name"), d.getString("email"), roles.isEmpty() ? "READ" : roles.get(0),
                    d.getList("appRoles", String.class, List.of()), d.getString("provider"), d.getDate("firstLoginAt").toInstant(),
                    d.getDate("lastLoginAt").toInstant(), d.get("loginCount", Number.class) == null ? 0 : d.get("loginCount", Number.class).longValue()));
        }
        return out;
    }
}
