package com.jeopardy.console.incidents;

import com.mongodb.MongoWriteException;
import com.mongodb.ErrorCategory;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Accumulators;
import com.mongodb.client.model.Aggregates;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@code incidents} in MongoDB (spec 005, FR-064). At most one active incident per fingerprint, enforced by a unique
 * index on {@code activeFingerprint}, which is present only while the incident is OPEN or ACKNOWLEDGED. Spikes are
 * found in {@code fallouts}, so incidents work without ClickHouse.
 */
@Repository
public class IncidentStore {

    static final List<String> ACTIVE = List.of("OPEN", "ACKNOWLEDGED");

    public record SpikeCandidate(String templateId, String errorCode, String orderType, int currentCount, double baselineAvg,
                                 double spikeMultiplier, List<String> sampleEntityKeys) {
    }

    private final MongoCollection<Document> incidents;
    private final MongoCollection<Document> fallouts;
    private final MongoCollection<Document> leases;

    public IncidentStore(MongoDatabase db) {
        this.incidents = db.getCollection("incidents");
        this.fallouts = db.getCollection("fallouts");
        this.leases = db.getCollection("console_leases");
    }

    /** One console instance runs the scan at a time: a lease that expires, so a stopped instance never blocks it. */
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

    /**
     * Groups of distinct orders that fell out on the same step with the same error in the window, compared with the
     * average per window over the previous hour.
     */
    public List<SpikeCandidate> detectSpikes(int minEntities, double minMultiplier, Duration window, Instant now) {
        Date windowStart = Date.from(now.minus(window));
        Date baselineStart = Date.from(now.minus(window).minus(Duration.ofHours(1)));
        double baselineWindows = Math.max(1.0, Duration.ofHours(1).toMinutes() / (double) window.toMinutes());

        Map<String, Integer> baseline = new HashMap<>();
        for (Document g : fallouts.aggregate(List.of(
                Aggregates.match(Filters.and(Filters.gte("openedAt", baselineStart), Filters.lt("openedAt", windowStart),
                        Filters.exists("errorCode"))),
                Aggregates.group(groupKey(), Accumulators.addToSet("entities", "$entityKey")),
                Aggregates.project(new Document("n", new Document("$size", "$entities")))))) {
            baseline.put(key(g.get("_id", Document.class)), g.getInteger("n", 0));
        }

        List<SpikeCandidate> out = new ArrayList<>();
        for (Document g : fallouts.aggregate(List.of(
                Aggregates.match(Filters.and(Filters.gte("openedAt", windowStart), Filters.exists("errorCode"))),
                Aggregates.group(groupKey(), Accumulators.addToSet("entities", "$entityKey")),
                Aggregates.project(new Document("entities", 1).append("n", new Document("$size", "$entities"))),
                Aggregates.match(Filters.gte("n", minEntities)),
                Aggregates.sort(Sorts.descending("n")),
                Aggregates.limit(20)))) {
            Document id = g.get("_id", Document.class);
            int cur = g.getInteger("n", 0);
            double base = Math.max(0.5, baseline.getOrDefault(key(id), 0) / baselineWindows);
            double mult = Math.round(cur / base * 10.0) / 10.0;
            if (mult < minMultiplier) {
                continue;
            }
            @SuppressWarnings("unchecked")
            List<String> entities = (List<String>) g.get("entities");
            out.add(new SpikeCandidate(str(id, "templateId", "UNKNOWN"), str(id, "errorCode", "UNKNOWN"), str(id, "orderType", "ALL"),
                    cur, base, mult, entities.stream().sorted().limit(5).toList()));
        }
        return out;
    }

    private static Document groupKey() {
        return new Document("templateId", "$templateId").append("errorCode", "$errorCode").append("orderType", "$orderType");
    }

    private static String key(Document id) {
        return id.getString("templateId") + "|" + id.getString("errorCode") + "|" + id.getString("orderType");
    }

    private static String str(Document d, String f, String dflt) {
        String v = d.getString(f);
        return v == null || v.isBlank() ? dflt : v;
    }

    public List<IncidentDto> list(boolean activeOnly, int limit) {
        Bson filter = activeOnly ? Filters.in("status", ACTIVE) : new Document();
        List<IncidentDto> out = new ArrayList<>();
        incidents.find(filter).sort(Sorts.descending("openedAt")).limit(Math.max(1, Math.min(100, limit)))
                .forEach(d -> out.add(map(d)));
        if (activeOnly) {
            out.sort((a, b) -> a.severity().equals(b.severity())
                    ? Integer.compare(b.impactedEntityCount(), a.impactedEntityCount())
                    : "CRITICAL".equals(a.severity()) ? -1 : 1);
        }
        return out;
    }

    public Optional<IncidentDto> findById(String id) {
        return Optional.ofNullable(incidents.find(Filters.eq("_id", id)).first()).map(IncidentStore::map);
    }

    public Optional<IncidentDto> findActiveByFingerprint(String fp) {
        return Optional.ofNullable(incidents.find(Filters.eq("activeFingerprint", fp)).first()).map(IncidentStore::map);
    }

    /** Storm suppression: the active incident that already covers this alert's error, or its step on the same order type. */
    public Optional<IncidentDto> findActiveMatching(String templateId, String errorCode, String orderType) {
        List<Bson> any = new ArrayList<>();
        if (errorCode != null && !errorCode.isBlank() && !"UNKNOWN".equals(errorCode)) {
            any.add(Filters.eq("errorCode", errorCode));
        }
        if (templateId != null && !templateId.isBlank() && !"UNKNOWN".equals(templateId)) {
            any.add(Filters.and(Filters.eq("templateId", templateId),
                    Filters.in("orderType", orderType == null ? "ALL" : orderType, "ALL")));
        }
        if (any.isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(incidents.find(Filters.and(Filters.in("status", ACTIVE), Filters.or(any)))
                .sort(Sorts.descending("impactedEntityCount")).first()).map(IncidentStore::map);
    }

    /** Inserts a new active incident; empty when another instance opened one for the same fingerprint first. */
    public Optional<IncidentDto> insertActive(IncidentDto inc) {
        try {
            Document d = toDoc(inc).append("activeFingerprint", inc.fingerprint());
            d.values().removeIf(java.util.Objects::isNull); // unset, not null: the validator types resolvedAt as a date
            incidents.insertOne(d);
            return Optional.of(inc);
        } catch (MongoWriteException e) {
            if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
                return Optional.empty();
            }
            throw e;
        }
    }

    public IncidentDto save(IncidentDto inc) {
        Document d = toDoc(inc);
        Bson extra = inc.isActive() ? Updates.set("activeFingerprint", inc.fingerprint()) : Updates.unset("activeFingerprint");
        List<Bson> sets = new ArrayList<>();
        d.forEach((k, v) -> {
            if (!"_id".equals(k)) {
                sets.add(v == null ? Updates.unset(k) : Updates.set(k, v));
            }
        });
        sets.add(extra);
        incidents.updateOne(Filters.eq("_id", inc.incidentId()), Updates.combine(sets));
        return findById(inc.incidentId()).orElse(inc);
    }

    /** Resolves active incidents not seen for {@code quiet}. @return how many */
    public List<IncidentDto> resolveQuiet(Duration quiet, Instant now) {
        List<IncidentDto> resolved = new ArrayList<>();
        incidents.find(Filters.and(Filters.in("status", ACTIVE), Filters.lt("lastSeenAt", Date.from(now.minus(quiet)))))
                .forEach(d -> {
                    IncidentDto c = map(d);
                    resolved.add(save(withStatus(c, "RESOLVED", c.acknowledgedBy(), c.acknowledgedAt(), now, now)));
                });
        return resolved;
    }

    static IncidentDto withStatus(IncidentDto c, String status, String ackBy, Instant ackAt, Instant resolvedAt, Instant now) {
        return new IncidentDto(c.incidentId(), c.fingerprint(), c.domain(), c.templateId(), c.errorCode(), c.orderType(), status,
                c.severity(), c.title(), c.current5mCount(), c.baseline5mAvg(), c.spikeMultiplier(), c.impactedEntityCount(),
                c.sampleEntityKeys(), ackBy, ackAt, c.openedAt(), c.lastSeenAt(), resolvedAt, now);
    }

    private static Document toDoc(IncidentDto i) {
        return new Document("_id", i.incidentId()).append("fingerprint", i.fingerprint()).append("domain", i.domain())
                .append("templateId", i.templateId()).append("errorCode", i.errorCode()).append("orderType", i.orderType())
                .append("status", i.status()).append("severity", i.severity()).append("title", i.title())
                .append("currentCount", i.current5mCount()).append("baselineAvg", i.baseline5mAvg())
                .append("spikeMultiplier", i.spikeMultiplier()).append("impactedEntityCount", i.impactedEntityCount())
                .append("sampleEntityKeys", i.sampleEntityKeys() == null ? List.of() : i.sampleEntityKeys())
                .append("acknowledgedBy", i.acknowledgedBy()).append("acknowledgedAt", date(i.acknowledgedAt()))
                .append("openedAt", date(i.openedAt())).append("lastSeenAt", date(i.lastSeenAt()))
                .append("resolvedAt", date(i.resolvedAt())).append("updatedAt", date(i.updatedAt()));
    }

    @SuppressWarnings("unchecked")
    private static IncidentDto map(Document d) {
        return new IncidentDto(d.getString("_id"), d.getString("fingerprint"), d.getString("domain"), d.getString("templateId"),
                d.getString("errorCode"), d.getString("orderType"), d.getString("status"), d.getString("severity"),
                d.getString("title"), d.getInteger("currentCount", 0), num(d.get("baselineAvg")), num(d.get("spikeMultiplier")),
                d.getInteger("impactedEntityCount", 0), (List<String>) d.get("sampleEntityKeys", List.class),
                d.getString("acknowledgedBy"), inst(d.getDate("acknowledgedAt")), inst(d.getDate("openedAt")),
                inst(d.getDate("lastSeenAt")), inst(d.getDate("resolvedAt")), inst(d.getDate("updatedAt")));
    }

    private static double num(Object o) {
        return o instanceof Number n ? n.doubleValue() : 0.0;
    }

    private static Date date(Instant i) {
        return i == null ? null : Date.from(i);
    }

    private static Instant inst(Date d) {
        return d == null ? null : d.toInstant();
    }
}
