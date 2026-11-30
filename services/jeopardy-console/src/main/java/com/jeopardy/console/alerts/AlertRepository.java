package com.jeopardy.console.alerts;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.Sorts;
import org.bson.Document;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Teams alerting config and delivery log on MongoDB (spec 005, FR-031..FR-033): {@code notification_channels},
 * {@code alert_rules}, {@code alert_deliveries}. Webhook URLs are stored encrypted; {@link #listChannels()} returns
 * them masked, {@link #findChannelById} decrypted (for sending only).
 */
@Repository
public class AlertRepository {

    private final MongoCollection<Document> channels;
    private final MongoCollection<Document> rules;
    private final MongoCollection<Document> deliveries;
    private final ChannelCrypto crypto;

    public AlertRepository(MongoDatabase db, ChannelCrypto crypto) {
        this.channels = db.getCollection("notification_channels");
        this.rules = db.getCollection("alert_rules");
        this.deliveries = db.getCollection("alert_deliveries");
        this.crypto = crypto;
    }

    public List<AlertDtos.NotificationChannelDto> listChannels() {
        List<AlertDtos.NotificationChannelDto> out = new ArrayList<>();
        for (Document d : channels.find().sort(Sorts.ascending("_id"))) {
            out.add(channel(d, ChannelCrypto.mask(plain(d))));
        }
        return out;
    }

    /** With the webhook URL decrypted: for sending, never returned by the API. */
    public Optional<AlertDtos.NotificationChannelDto> findChannelById(String channelId) {
        Document d = channels.find(Filters.eq("_id", channelId)).first();
        return Optional.ofNullable(d).map(x -> channel(x, plain(x)));
    }

    public boolean channelExists(String channelId) {
        return channels.countDocuments(Filters.eq("_id", channelId)) > 0;
    }

    /** Stores the channel; a null webhook URL keeps the stored one. Returns it masked. */
    public AlertDtos.NotificationChannelDto upsertChannel(AlertDtos.NotificationChannelDto ch) {
        Document existing = channels.find(Filters.eq("_id", ch.channelId())).first();
        String encrypted = ch.webhookUrl() != null ? crypto.encrypt(ch.webhookUrl(), ch.channelId())
                : existing == null ? null : existing.getString("webhookUrlEnc");
        Document d = new Document("_id", ch.channelId()).append("name", ch.name()).append("channelType", ch.channelType())
                .append("webhookUrlEnc", encrypted).append("config", new Document(ch.config() == null ? Map.of() : ch.config()))
                .append("enabled", ch.enabled()).append("createdBy", existing == null ? ch.createdBy() : existing.getString("createdBy"))
                .append("createdAt", existing == null ? new Date() : existing.getDate("createdAt")).append("updatedAt", new Date());
        channels.replaceOne(Filters.eq("_id", ch.channelId()), d, new ReplaceOptions().upsert(true));
        return channel(d, ChannelCrypto.mask(plain(d)));
    }

    public boolean deleteChannel(String channelId) {
        return channels.deleteOne(Filters.eq("_id", channelId)).getDeletedCount() == 1;
    }

    public List<AlertDtos.AlertRoutingRuleDto> listRules(boolean enabledOnly) {
        List<AlertDtos.AlertRoutingRuleDto> out = new ArrayList<>();
        for (Document d : rules.find(enabledOnly ? Filters.ne("enabled", false) : new Document())
                .sort(Sorts.ascending("priority", "_id"))) {
            out.add(rule(d));
        }
        return out;
    }

    public Optional<AlertDtos.AlertRoutingRuleDto> findRuleById(String ruleId) {
        return Optional.ofNullable(rules.find(Filters.eq("_id", ruleId)).first()).map(AlertRepository::rule);
    }

    public AlertDtos.AlertRoutingRuleDto upsertRule(AlertDtos.AlertRoutingRuleDto r) {
        Document existing = rules.find(Filters.eq("_id", r.ruleId())).first();
        Document d = new Document("_id", r.ruleId()).append("name", r.name()).append("priority", r.priority())
                .append("match", new Document(r.match())).append("channelIds", r.channelIds())
                .append("dedupeWindowMinutes", r.dedupeWindowMinutes()).append("quietHours", new Document(r.quietHours()))
                .append("enabled", r.enabled()).append("createdBy", existing == null ? r.createdBy() : existing.getString("createdBy"))
                .append("createdAt", existing == null ? new Date() : existing.getDate("createdAt")).append("updatedAt", new Date());
        rules.replaceOne(Filters.eq("_id", r.ruleId()), d, new ReplaceOptions().upsert(true));
        return rule(d);
    }

    public boolean deleteRule(String ruleId) {
        return rules.deleteOne(Filters.eq("_id", ruleId)).getDeletedCount() == 1;
    }

    /** A delivery with this dedupe key was SENT (or dry-run) within the window. */
    public boolean existsRecentDelivery(String dedupeKey, int windowMinutes) {
        if (windowMinutes <= 0) {
            return false;
        }
        Date since = Date.from(Instant.now().minusSeconds(windowMinutes * 60L));
        return deliveries.countDocuments(Filters.and(Filters.eq("dedupeKey", dedupeKey), Filters.gte("sentAt", since),
                Filters.in("status", "SENT", "DRY_RUN"))) > 0;
    }

    public AlertDtos.AlertDeliveryDto insertDelivery(AlertDtos.AlertDeliveryDto d) {
        Document doc = new Document("_id", d.deliveryId()).append("dedupeKey", d.dedupeKey()).append("alertKind", d.alertKind())
                .append("status", d.status()).append("sentAt", Date.from(d.sentAt() == null ? Instant.now() : d.sentAt()));
        put(doc, "ruleId", d.ruleId());
        put(doc, "channelId", d.channelId());
        put(doc, "entityKey", d.entityKey());
        put(doc, "incidentId", d.incidentId());
        put(doc, "severity", d.severity());
        put(doc, "httpStatus", d.httpStatus());
        put(doc, "errorMessage", d.errorMessage());
        if (d.payloadPreview() != null) {
            doc.append("payloadPreview", new Document(d.payloadPreview()));
        }
        deliveries.insertOne(doc);
        return d;
    }

    public List<AlertDtos.AlertDeliveryDto> listDeliveries(int limit) {
        List<AlertDtos.AlertDeliveryDto> out = new ArrayList<>();
        for (Document d : deliveries.find().sort(Sorts.descending("sentAt")).limit(Math.max(1, Math.min(limit, 500)))) {
            Document preview = d.get("payloadPreview", Document.class);
            out.add(new AlertDtos.AlertDeliveryDto(d.getString("_id"), d.getString("dedupeKey"), d.getString("ruleId"),
                    d.getString("channelId"), d.getString("entityKey"), d.getString("incidentId"), d.getString("alertKind"),
                    d.getString("severity"), d.getString("status"), d.getInteger("httpStatus"), d.getString("errorMessage"),
                    preview == null ? null : new LinkedHashMap<>(preview), instant(d.getDate("sentAt"))));
        }
        return out;
    }

    private String plain(Document d) {
        String enc = d.getString("webhookUrlEnc");
        return enc == null ? null : crypto.decrypt(enc, d.getString("_id"));
    }

    private static AlertDtos.NotificationChannelDto channel(Document d, String url) {
        Document cfg = d.get("config", Document.class);
        return new AlertDtos.NotificationChannelDto(d.getString("_id"), d.getString("name"), d.getString("channelType"), url,
                cfg == null ? Map.of() : new LinkedHashMap<>(cfg), !Boolean.FALSE.equals(d.get("enabled")),
                d.getString("createdBy"), instant(d.getDate("createdAt")), instant(d.getDate("updatedAt")));
    }

    @SuppressWarnings("unchecked")
    private static AlertDtos.AlertRoutingRuleDto rule(Document d) {
        Document match = d.get("match", Document.class);
        Document quiet = d.get("quietHours", Document.class);
        return new AlertDtos.AlertRoutingRuleDto(d.getString("_id"), d.getString("name"), d.getInteger("priority", 50),
                match == null ? Map.of() : new LinkedHashMap<>(match), d.getList("channelIds", String.class, List.of()),
                d.getInteger("dedupeWindowMinutes", 30), quiet == null ? Map.of() : new LinkedHashMap<>(quiet),
                !Boolean.FALSE.equals(d.get("enabled")), d.getString("createdBy"), instant(d.getDate("createdAt")),
                instant(d.getDate("updatedAt")));
    }

    private static void put(Document d, String k, Object v) {
        if (v != null) {
            d.append(k, v);
        }
    }

    private static Instant instant(Date d) {
        return d == null ? null : d.toInstant();
    }
}
