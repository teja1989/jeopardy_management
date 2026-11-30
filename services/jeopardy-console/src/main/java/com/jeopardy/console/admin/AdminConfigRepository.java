package com.jeopardy.console.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jeopardy.console.admin.dto.EventAdapterRecord;
import com.jeopardy.console.admin.dto.EventAdapterRequest;
import com.jeopardy.console.admin.dto.JourneyBlueprintRequest;
import com.jeopardy.console.admin.dto.MilestoneTemplateRecord;
import com.jeopardy.console.admin.dto.MilestoneTemplateRequest;
import com.jeopardy.console.admin.dto.OrderFamilyRecord;
import com.jeopardy.console.admin.dto.PublishResponse;
import com.jeopardy.console.journeys.JourneyBlueprintRecord;
import com.jeopardy.engine.store.config.StudioStore;
import com.jeopardy.engine.store.config.StudioStore.Item;
import com.jeopardy.engine.store.config.StudioStore.Kind;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Sorts;
import org.bson.Document;
import org.bson.json.JsonMode;
import org.bson.json.JsonWriterSettings;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Workflow Studio's data on MongoDB (spec 005, FR-060), with the same methods the Postgres repository had, so the
 * studio service and its DTOs stay as they were. Versions are kept; saving makes a new active version.
 */
@Repository
public class AdminConfigRepository {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonWriterSettings RELAXED = JsonWriterSettings.builder().outputMode(JsonMode.RELAXED).build();

    private final StudioStore studio;
    private final MongoCollection<Document> publications;

    public AdminConfigRepository(MongoDatabase db) {
        this.studio = new StudioStore(db);
        this.publications = db.getCollection("config_publications");
    }

    // ------------------------------------------------------------------ order families

    public List<OrderFamilyRecord> findAllOrderFamilies() {
        return studio.all(Kind.ORDER_FAMILY).stream().map(i -> new OrderFamilyRecord(i.id(), (String) i.fields().get("orderFamily"),
                (String) i.fields().get("description"), instant(i))).toList();
    }

    public OrderFamilyRecord upsertOrderFamily(OrderFamilyRecord req) {
        Item i = studio.upsertOrderFamily(req.orderType().trim(), req.orderFamily().trim(), req.description(), actor(), "console");
        return new OrderFamilyRecord(i.id(), (String) i.fields().get("orderFamily"), (String) i.fields().get("description"), instant(i));
    }

    public int deleteOrderFamily(String orderType) {
        return (int) studio.delete(Kind.ORDER_FAMILY, orderType);
    }

    // ------------------------------------------------------------------ adapters

    public List<EventAdapterRecord> findActiveAdapters() {
        return studio.active(Kind.ADAPTER).stream().map(AdminConfigRepository::adapter).toList();
    }

    public List<EventAdapterRecord> findAdapterVersions(String adapterId) {
        return studio.versions(Kind.ADAPTER, adapterId).stream().map(AdminConfigRepository::adapter).toList();
    }

    public boolean existsActiveAdapter(String adapterId) {
        return studio.active(Kind.ADAPTER).stream().anyMatch(i -> i.id().equals(adapterId));
    }

    public EventAdapterRecord createNewAdapterVersion(EventAdapterRequest req) {
        return adapter(studio.newVersion(Kind.ADAPTER, req.adapterId().trim(), doc(req.definition()),
                Map.of("sourceTopic", req.sourceTopic().trim()), actor(), "console"));
    }

    // ------------------------------------------------------------------ templates

    public List<MilestoneTemplateRecord> findActiveTemplates() {
        return studio.active(Kind.TEMPLATE).stream().map(AdminConfigRepository::template).toList();
    }

    public List<MilestoneTemplateRecord> findTemplateVersions(String templateId) {
        return studio.versions(Kind.TEMPLATE, templateId).stream().map(AdminConfigRepository::template).toList();
    }

    public boolean existsActiveTemplate(String templateId) {
        return studio.active(Kind.TEMPLATE).stream().anyMatch(i -> i.id().equals(templateId));
    }

    public MilestoneTemplateRecord createNewTemplateVersion(MilestoneTemplateRequest req) {
        return template(studio.newVersion(Kind.TEMPLATE, req.templateId().trim(), doc(req.definition()),
                Map.of("defaultDisplayName", req.defaultDisplayName().trim(), "domain", req.domain().trim()),
                actor(), "console"));
    }

    // ------------------------------------------------------------------ workflows (blueprints)

    public List<JourneyBlueprintRecord> findActiveBlueprints() {
        return studio.active(Kind.WORKFLOW).stream().map(AdminConfigRepository::blueprint).toList();
    }

    public List<JourneyBlueprintRecord> findAllLatestBlueprints() {
        return studio.latest(Kind.WORKFLOW).stream().map(AdminConfigRepository::blueprint)
                .sorted(Comparator.comparing((JourneyBlueprintRecord r) -> r.orderType() == null ? "" : r.orderType(),
                        String.CASE_INSENSITIVE_ORDER).thenComparing(r -> r.blueprintId() == null ? "" : r.blueprintId(),
                        String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    public JourneyBlueprintRecord setBlueprintActive(String blueprintId, boolean active) {
        if (blueprintId == null || blueprintId.isBlank()) {
            throw new IllegalArgumentException("blueprintId is required");
        }
        return studio.setActive(Kind.WORKFLOW, blueprintId.trim(), active).map(AdminConfigRepository::blueprint)
                .orElseThrow(() -> new IllegalArgumentException("Blueprint not found: " + blueprintId));
    }

    /** Removes the workflow from future publications. Entities pinned to its versions keep them (publications are kept). */
    public int deleteBlueprint(String blueprintId) {
        long n = studio.delete(Kind.WORKFLOW, blueprintId.trim());
        if (n == 0) {
            throw new IllegalArgumentException("Blueprint not found: " + blueprintId);
        }
        return (int) n;
    }

    public List<JourneyBlueprintRecord> findBlueprintVersions(String blueprintId) {
        return studio.versions(Kind.WORKFLOW, blueprintId).stream().map(AdminConfigRepository::blueprint).toList();
    }

    public boolean existsActiveBlueprint(String blueprintId) {
        return studio.active(Kind.WORKFLOW).stream().anyMatch(i -> i.id().equals(blueprintId));
    }

    public JourneyBlueprintRecord createNewBlueprintVersion(JourneyBlueprintRequest req) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("orderType", req.orderType().trim());
        fields.put("entityLevel", req.normalizedEntityLevel());
        if (req.itemType() != null && !req.itemType().isBlank()) {
            fields.put("itemType", req.itemType().trim());
        }
        return blueprint(studio.newVersion(Kind.WORKFLOW, req.blueprintId().trim(), doc(req.definition()), fields,
                actor(), "console"));
    }

    // ------------------------------------------------------------------ publications

    public List<PublishResponse> findRecentPublishes(int limit) {
        return publications.find().sort(Sorts.descending("publishedAt", "_id")).limit(Math.max(1, Math.min(limit, 100)))
                .map(d -> {
                    Document audit = d.get("audit", Document.class) == null ? new Document() : d.get("audit", Document.class);
                    Document counts = audit.get("counts", Document.class) == null ? new Document() : audit.get("counts", Document.class);
                    Map<String, Object> summary = new LinkedHashMap<>(audit);
                    return new PublishResponse("pub-v" + d.getInteger("bundleVersion", 0), d.getInteger("bundleVersion", 0),
                            "mongodb://config_publications", null, "PUBLISHED", d.getString("publishedBy"),
                            d.getDate("publishedAt") == null ? null : d.getDate("publishedAt").toInstant(),
                            counts.getInteger("orderFamilies", 0), counts.getInteger("adapters", 0),
                            counts.getInteger("templates", 0), counts.getInteger("blueprints", 0), summary);
                }).into(new java.util.ArrayList<>());
    }

    // ------------------------------------------------------------------ mapping

    /** Changes are attributed to the signed-in user; a createdBy in the request body is ignored. */
    private static String actor() {
        try {
            return com.jeopardy.console.auth.CurrentUser.name();
        } catch (IllegalStateException e) {
            return "system";
        }
    }

    private static Document doc(JsonNode definition) {
        try {
            return Document.parse(JSON.writeValueAsString(definition == null ? JSON.createObjectNode() : definition));
        } catch (Exception e) {
            throw new IllegalArgumentException("definition is not valid JSON", e);
        }
    }

    private static JsonNode json(Document d) {
        try {
            return JSON.readTree(d.toJson(RELAXED));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static Instant instant(Item i) {
        return i.createdAt() == null ? null : i.createdAt().toInstant();
    }

    private static EventAdapterRecord adapter(Item i) {
        return new EventAdapterRecord(i.id(), i.version(), (String) i.fields().get("sourceTopic"), i.active(), json(i.definition()),
                i.createdBy(), instant(i));
    }

    private static MilestoneTemplateRecord template(Item i) {
        return new MilestoneTemplateRecord(i.id(), i.version(), (String) i.fields().get("defaultDisplayName"),
                (String) i.fields().get("domain"), i.active(), json(i.definition()), i.createdBy(), instant(i));
    }

    private static JourneyBlueprintRecord blueprint(Item i) {
        return new JourneyBlueprintRecord(i.id(), i.version(), (String) i.fields().get("entityLevel"), (String) i.fields().get("orderType"),
                (String) i.fields().get("itemType"), i.active(), json(i.definition()), i.createdBy(), instant(i));
    }
}
