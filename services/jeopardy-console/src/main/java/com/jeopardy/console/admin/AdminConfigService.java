package com.jeopardy.console.admin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.jeopardy.console.admin.dto.EventAdapterRecord;
import com.jeopardy.console.admin.dto.EventAdapterRequest;
import com.jeopardy.console.journeys.JourneyBlueprintRecord;
import com.jeopardy.console.admin.dto.JourneyBlueprintRequest;
import com.jeopardy.console.admin.dto.MilestoneTemplateRecord;
import com.jeopardy.console.admin.dto.MilestoneTemplateRequest;
import com.jeopardy.console.admin.dto.OrderFamilyRecord;
import com.jeopardy.console.admin.dto.PublishResponse;
import com.jeopardy.console.common.ConflictException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class AdminConfigService {

    private static final Logger log = LoggerFactory.getLogger(AdminConfigService.class);
    private final AdminConfigRepository repository;
    private final com.jeopardy.engine.store.config.StudioStore studio;

    /**
     * Workflow Studio (spec 005, FR-060): edits versioned config in MongoDB; publishing assembles the active versions,
     * validates them as the processor and engine will load them, and stores an audited publication.
     */
    public AdminConfigService(AdminConfigRepository repository, com.mongodb.client.MongoDatabase db) {
        this.repository = repository;
        this.studio = new com.jeopardy.engine.store.config.StudioStore(db);
    }

    // -------------------------------------------------------------------------
    // 3-Block Library & Order Family CRUD
    // -------------------------------------------------------------------------

    public List<OrderFamilyRecord> listOrderFamilies() {
        return repository.findAllOrderFamilies();
    }

    public OrderFamilyRecord upsertOrderFamily(OrderFamilyRecord req) {
        return repository.upsertOrderFamily(req);
    }

    public void deleteOrderFamily(String orderType) {
        if (orderType == null || orderType.isBlank()) {
            throw new IllegalArgumentException("orderType is required");
        }
        String trimmed = orderType.trim();
        int deleted = repository.deleteOrderFamily(trimmed);
        if (deleted == 0) {
            throw new IllegalArgumentException("Order family mapping not found: " + trimmed);
        }
    }

    public List<EventAdapterRecord> listActiveAdapters() {
        return repository.findActiveAdapters();
    }

    public List<EventAdapterRecord> listAdapterVersions(String adapterId) {
        return repository.findAdapterVersions(adapterId);
    }

    public EventAdapterRecord createAdapterVersion(EventAdapterRequest req) {
        return repository.createNewAdapterVersion(req);
    }

    public List<MilestoneTemplateRecord> listActiveTemplates() {
        return repository.findActiveTemplates();
    }

    public List<MilestoneTemplateRecord> listTemplateVersions(String templateId) {
        return repository.findTemplateVersions(templateId);
    }

    public MilestoneTemplateRecord createTemplateVersion(MilestoneTemplateRequest req) {
        return repository.createNewTemplateVersion(req);
    }

    public List<JourneyBlueprintRecord> listActiveBlueprints() {
        return repository.findActiveBlueprints();
    }

    public List<JourneyBlueprintRecord> listAllLatestBlueprints() {
        return repository.findAllLatestBlueprints();
    }

    public List<JourneyBlueprintRecord> listBlueprintVersions(String blueprintId) {
        return repository.findBlueprintVersions(blueprintId);
    }

    public JourneyBlueprintRecord createBlueprintVersion(JourneyBlueprintRequest req) {
        validateBlueprintUniqueness(req);
        return repository.createNewBlueprintVersion(req);
    }

    private void validateBlueprintUniqueness(JourneyBlueprintRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("Blueprint request is required");
        }
        String reqId = req.blueprintId() == null ? "" : req.blueprintId().trim();
        if (reqId.isBlank()) {
            throw new IllegalArgumentException("blueprintId is required");
        }
        String reqOrderType = req.orderType() == null ? "" : req.orderType().trim().toUpperCase(Locale.ROOT);
        if (reqOrderType.isBlank()) {
            throw new IllegalArgumentException("orderType is required");
        }
        String reqItemType = (req.itemType() == null || req.itemType().isBlank())
                ? ""
                : req.itemType().trim().toUpperCase(Locale.ROOT);
        String reqLevel = normalizeEntityLevel(req.normalizedEntityLevel());

        JsonNode def = req.definition();
        JsonNode nameNode = def != null ? def.get("displayName") : null;
        String rawDisplayName = (nameNode != null && !nameNode.isNull())
                ? nameNode.asText("").trim()
                : "";
        if (def != null && def.has("displayName") && rawDisplayName.isBlank()) {
            throw new IllegalArgumentException("Workflow name cannot be blank");
        }
        JsonNode activeNode = def != null ? def.get("active") : null;
        boolean reqActive = activeNode == null || activeNode.isNull() || activeNode.asBoolean(true);

        List<JourneyBlueprintRecord> existing = repository.findAllLatestBlueprints();
        if (existing == null || existing.isEmpty()) {
            return;
        }
        for (JourneyBlueprintRecord other : existing) {
            if (other == null || other.blueprintId() == null) {
                continue;
            }
            if (other.blueprintId().trim().equalsIgnoreCase(reqId)) {
                continue;
            }
            String otherName = extractDisplayName(other);
            if (!rawDisplayName.isBlank() && !otherName.isBlank()
                    && rawDisplayName.equalsIgnoreCase(otherName)) {
                throw new ConflictException(
                        "A workflow named '" + rawDisplayName + "' already exists ("
                                + other.blueprintId() + "). Please choose a unique workflow name.");
            }
            if (reqActive && other.active()) {
                String otherOrderType = other.orderType() == null ? "" : other.orderType().trim().toUpperCase(Locale.ROOT);
                String otherItemType = (other.itemType() == null || other.itemType().isBlank())
                        ? ""
                        : other.itemType().trim().toUpperCase(Locale.ROOT);
                String otherLevel = normalizeEntityLevel(other.entityLevel());
                if (reqOrderType.equals(otherOrderType)
                        && reqItemType.equals(otherItemType)
                        && reqLevel.equals(otherLevel)) {
                    String scope = reqItemType.isBlank()
                            ? reqOrderType + " (" + reqLevel + ")"
                            : reqOrderType + " · " + reqItemType + " (" + reqLevel + ")";
                    throw new ConflictException(
                            "Active workflow '" + otherName + "' already tracks " + scope
                                    + ". Edit that workflow, disable it first, or choose a distinct Item Type.");
                }
            }
        }
    }

    private static String normalizeEntityLevel(String raw) {
        if (raw == null || raw.isBlank()) {
            return "ORDER";
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if ("ITEM".equals(upper)) {
            return "ORDER_ITEM";
        }
        return upper;
    }

    private static String extractDisplayName(JourneyBlueprintRecord bp) {
        if (bp.definition() != null) {
            JsonNode nameNode = bp.definition().get("displayName");
            if (nameNode != null && !nameNode.isNull()) {
                String s = nameNode.asText("").trim();
                if (!s.isBlank()) {
                    return s;
                }
            }
        }
        return bp.blueprintId() == null ? "" : bp.blueprintId().trim();
    }

    public record BlueprintMutationResponse(
            String blueprintId,
            boolean active,
            boolean deleted,
            int affectedVersions,
            boolean published,
            Integer bundleVersion,
            JourneyBlueprintRecord blueprint) {
    }

    public BlueprintMutationResponse setBlueprintActive(
            String blueprintId, boolean active, boolean publish, String actor) {
        if (active && blueprintId != null && !blueprintId.isBlank()) {
            String targetId = blueprintId.trim();
            List<JourneyBlueprintRecord> all = repository.findAllLatestBlueprints();
            if (all != null) {
                JourneyBlueprintRecord target = all.stream()
                        .filter(b -> b != null && b.blueprintId() != null
                                && b.blueprintId().trim().equalsIgnoreCase(targetId))
                        .findFirst()
                        .orElse(null);
                if (target != null) {
                    String tOrder = target.orderType() == null ? "" : target.orderType().trim().toUpperCase(Locale.ROOT);
                    String tItem = (target.itemType() == null || target.itemType().isBlank())
                            ? ""
                            : target.itemType().trim().toUpperCase(Locale.ROOT);
                    String tLevel = normalizeEntityLevel(target.entityLevel());
                    for (JourneyBlueprintRecord other : all) {
                        if (other == null || other.blueprintId() == null
                                || other.blueprintId().trim().equalsIgnoreCase(targetId)
                                || !other.active()) {
                            continue;
                        }
                        String oOrder = other.orderType() == null ? "" : other.orderType().trim().toUpperCase(Locale.ROOT);
                        String oItem = (other.itemType() == null || other.itemType().isBlank())
                                ? ""
                                : other.itemType().trim().toUpperCase(Locale.ROOT);
                        String oLevel = normalizeEntityLevel(other.entityLevel());
                        if (tOrder.equals(oOrder) && tItem.equals(oItem) && tLevel.equals(oLevel)) {
                            throw new ConflictException(
                                    "Cannot enable: active workflow '" + extractDisplayName(other)
                                            + "' already tracks " + tOrder
                                            + (tItem.isBlank() ? "" : " · " + tItem) + " (" + tLevel + ").");
                        }
                    }
                }
            }
        }
        JourneyBlueprintRecord updated = repository.setBlueprintActive(blueprintId, active);
        Integer bundleVersion = null;
        if (publish) {
            PublishResponse pub = publishActiveBundle(actor);
            bundleVersion = pub.bundleVersion();
        }
        return new BlueprintMutationResponse(
                updated.blueprintId(),
                updated.active(),
                false,
                1,
                publish,
                bundleVersion,
                updated);
    }

    public BlueprintMutationResponse deleteBlueprint(
            String blueprintId, boolean publish, String actor) {
        if (blueprintId == null || blueprintId.isBlank()) {
            throw new IllegalArgumentException("blueprintId is required");
        }
        String id = blueprintId.trim();
        int deleted = repository.deleteBlueprint(id);
        Integer bundleVersion = null;
        if (publish) {
            PublishResponse pub = publishActiveBundle(actor);
            bundleVersion = pub.bundleVersion();
        }
        return new BlueprintMutationResponse(
                id,
                false,
                true,
                deleted,
                publish,
                bundleVersion,
                null);
    }

    public List<PublishResponse> listPublishHistory(int limit) {
        return repository.findRecentPublishes(limit);
    }

    // -------------------------------------------------------------------------
    // Publish: validate the whole bundle, store an audited publication in MongoDB
    // -------------------------------------------------------------------------

    public PublishResponse publishActiveBundle(String publishedBy) {
        String actor = (publishedBy == null || publishedBy.isBlank()) ? "admin" : publishedBy.trim();
        int bundleVersion = studio.nextBundleVersion();
        com.jeopardy.engine.store.config.StudioStore.Assembly a;
        try {
            a = studio.assemble(bundleVersion, actor);
        } catch (Exception e) {
            throw new IllegalStateException("could not assemble the config bundle: " + e.getMessage(), e);
        }
        if (!a.valid()) {
            throw new IllegalArgumentException("Config does not validate, nothing published: " + String.join("; ", a.problems()));
        }
        Map<String, Object> summary = new LinkedHashMap<>(a.counts());
        summary.put("transport", "MONGODB");
        summary.put("contentHash", a.contentHash());
        if (studio.latestContentHash().filter(h -> h.equals(a.contentHash())).isPresent()) {
            // Nothing changed since the latest publication: no new version, nothing for the apps to reload.
            int current = bundleVersion - 1;
            return new PublishResponse("pub-v" + current, current, "mongodb://config_publications", null, "UNCHANGED",
                    actor, Instant.now(), a.counts().getOrDefault("orderFamilies", 0), a.counts().getOrDefault("adapters", 0),
                    a.counts().getOrDefault("templates", 0), a.counts().getOrDefault("blueprints", 0), summary);
        }
        studio.publish(a, bundleVersion, actor, "console", Map.of("counts", a.counts()));
        log.info("Published config bundle v{} from Workflow Studio by {} {}", bundleVersion, actor, a.counts());
        return new PublishResponse("pub-v" + bundleVersion, bundleVersion, "mongodb://config_publications", null, "PUBLISHED",
                actor, Instant.now(), a.counts().getOrDefault("orderFamilies", 0), a.counts().getOrDefault("adapters", 0),
                a.counts().getOrDefault("templates", 0), a.counts().getOrDefault("blueprints", 0), summary);
    }

    /** The editable config as YAML, for review or to bring git in line with MongoDB (spec 005, FR-060). */
    public String exportYaml() {
        try {
            com.jeopardy.engine.store.config.StudioStore.Assembly a = studio.assemble(studio.nextBundleVersion(), "export");
            com.fasterxml.jackson.databind.JsonNode tree = new ObjectMapper().readTree(a.json());
            return "# Exported from Jeopardy Workflow Studio. MongoDB is the working copy; see config/README.md.\n"
                    + new com.fasterxml.jackson.dataformat.yaml.YAMLMapper().writeValueAsString(tree);
        } catch (Exception e) {
            throw new IllegalStateException("could not export the config: " + e.getMessage(), e);
        }
    }
}
