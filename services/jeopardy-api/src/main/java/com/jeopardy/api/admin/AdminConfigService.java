package com.jeopardy.api.admin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.jeopardy.api.admin.dto.EventAdapterRecord;
import com.jeopardy.api.admin.dto.EventAdapterRequest;
import com.jeopardy.api.admin.dto.JourneyBlueprintRecord;
import com.jeopardy.api.admin.dto.JourneyBlueprintRequest;
import com.jeopardy.api.admin.dto.MilestoneTemplateRecord;
import com.jeopardy.api.admin.dto.MilestoneTemplateRequest;
import com.jeopardy.api.admin.dto.OrderFamilyRecord;
import com.jeopardy.api.admin.dto.PublishResponse;
import com.jeopardy.api.common.ConflictException;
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
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Service;

@Service
public class AdminConfigService {

    private static final Logger log = LoggerFactory.getLogger(AdminConfigService.class);
    private static final String ACTIVE_BUNDLE_KEY = "active-bundle";
    private static final String POSTGRES_CONFIG_TOPIC = "postgres://config_publish_audit";

    private final AdminConfigRepository repository;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final YAMLMapper yamlMapper;
    private final String configUpdatesTopic;
    private final Path defaultConfigDir;
    private final String publishMode;

    public AdminConfigService(
            AdminConfigRepository repository,
            KafkaTemplate<String, String> kafkaTemplate,
            ObjectMapper objectMapper,
            String configUpdatesTopic,
            Path defaultConfigDir) {
        this(repository, kafkaTemplate, objectMapper, configUpdatesTopic, defaultConfigDir, "HYBRID");
    }

    @Autowired
    public AdminConfigService(
            AdminConfigRepository repository,
            KafkaTemplate<String, String> kafkaTemplate,
            ObjectMapper objectMapper,
            @Value("${jeopardy.topics.config-updates:jeopardy.config.updates}") String configUpdatesTopic,
            @Value("${jeopardy.config-dir:}") Path defaultConfigDir,
            @Value("${jeopardy.config.publish-mode:HYBRID}") String publishMode) {
        this.repository = repository;
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.yamlMapper = new YAMLMapper();
        this.configUpdatesTopic = configUpdatesTopic;
        this.defaultConfigDir = (defaultConfigDir != null && !defaultConfigDir.toString().isBlank())
                ? defaultConfigDir.toAbsolutePath().normalize()
                : null;
        this.publishMode = normalizePublishMode(publishMode);
    }

    private static String normalizePublishMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "HYBRID";
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if ("POSTGRES".equals(upper) || "KAFKA".equals(upper) || "HYBRID".equals(upper)) {
            return upper;
        }
        return "HYBRID";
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
    // Hot-Reload Config Bundle Publisher (`jeopardy.config.updates`)
    // -------------------------------------------------------------------------

    public PublishResponse publishActiveBundle(String publishedBy) {
        String actor = (publishedBy == null || publishedBy.isBlank()) ? "admin" : publishedBy.trim();
        List<OrderFamilyRecord> families = repository.findAllOrderFamilies();
        List<EventAdapterRecord> adapters = repository.findActiveAdapters();
        List<MilestoneTemplateRecord> templates = repository.findActiveTemplates();
        List<JourneyBlueprintRecord> blueprints = repository.findActiveBlueprints();

        int bundleVersion = repository.nextBundleVersion();
        String publishId = "pub-" + UUID.randomUUID().toString().substring(0, 12);
        Instant publishedAt = Instant.now();

        Map<String, Object> bundle = new LinkedHashMap<>();
        bundle.put("bundleVersion", bundleVersion);
        bundle.put("publishId", publishId);
        bundle.put("publishedBy", actor);
        bundle.put("publishedAt", publishedAt.toString());
        bundle.put("orderFamilies", families);
        bundle.put("adapters", adapters);
        bundle.put("templates", templates);
        bundle.put("blueprints", blueprints);

        String bundleJson;
        try {
            bundleJson = objectMapper.writeValueAsString(bundle);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize active config bundle", e);
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("topic", configUpdatesTopic);
        summary.put("key", ACTIVE_BUNDLE_KEY);
        summary.put("familyCount", families.size());
        summary.put("adapterCount", adapters.size());
        summary.put("templateCount", templates.size());
        summary.put("blueprintCount", blueprints.size());
        summary.put("payloadBytes", bundleJson.length());

        if ("POSTGRES".equals(publishMode)) {
            summary.put("topic", POSTGRES_CONFIG_TOPIC);
            summary.put("transport", "POSTGRES");
            repository.insertPublishAudit(
                    publishId, bundleVersion, actor, publishedAt, null, "PUBLISHED", summary, bundleJson);
            log.info("Published config bundle v{} ({}) to PostgreSQL [families={}, adapters={}, templates={}, blueprints={}]",
                    bundleVersion, publishId,
                    families.size(), adapters.size(), templates.size(), blueprints.size());
            return new PublishResponse(
                    publishId,
                    bundleVersion,
                    POSTGRES_CONFIG_TOPIC,
                    null,
                    "PUBLISHED",
                    actor,
                    publishedAt,
                    families.size(),
                    adapters.size(),
                    templates.size(),
                    blueprints.size(),
                    summary);
        }

        if ("HYBRID".equals(publishMode)) {
            Long offset = null;
            String transport = "POSTGRES+KAFKA";
            String effectiveTopic = configUpdatesTopic;
            try {
                if (kafkaTemplate == null) {
                    throw new IllegalStateException("KafkaTemplate is not configured");
                }
                SendResult<String, String> sendResult = kafkaTemplate
                        .send(configUpdatesTopic, ACTIVE_BUNDLE_KEY, bundleJson)
                        .get(3, TimeUnit.SECONDS);
                offset = sendResult != null && sendResult.getRecordMetadata() != null
                        ? sendResult.getRecordMetadata().offset()
                        : null;
            } catch (Exception ex) {
                if (ex instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                transport = "POSTGRES_FALLBACK";
                effectiveTopic = POSTGRES_CONFIG_TOPIC;
                summary.put("kafkaWarning", ex.getMessage());
                log.warn("Kafka publish skipped/failed in HYBRID mode for bundle v{} ({}); persisting in PostgreSQL: {}",
                        bundleVersion, publishId, ex.getMessage());
            }

            summary.put("topic", effectiveTopic);
            summary.put("transport", transport);
            repository.insertPublishAudit(
                    publishId, bundleVersion, actor, publishedAt, offset, "PUBLISHED", summary, bundleJson);
            log.info("Published config bundle v{} ({}) via {} offset={} [families={}, adapters={}, templates={}, blueprints={}]",
                    bundleVersion, publishId, transport, offset,
                    families.size(), adapters.size(), templates.size(), blueprints.size());

            return new PublishResponse(
                    publishId,
                    bundleVersion,
                    effectiveTopic,
                    offset,
                    "PUBLISHED",
                    actor,
                    publishedAt,
                    families.size(),
                    adapters.size(),
                    templates.size(),
                    blueprints.size(),
                    summary);
        }

        // KAFKA mode: legacy strict Kafka publish (persisting bundleJson in PG on success)
        try {
            SendResult<String, String> sendResult = kafkaTemplate
                    .send(configUpdatesTopic, ACTIVE_BUNDLE_KEY, bundleJson)
                    .get(10, TimeUnit.SECONDS);
            Long offset = sendResult.getRecordMetadata() != null ? sendResult.getRecordMetadata().offset() : null;

            summary.put("transport", "KAFKA");
            repository.insertPublishAudit(
                    publishId, bundleVersion, actor, publishedAt, offset, "PUBLISHED", summary, bundleJson);
            log.info("Published config bundle v{} ({}) to {} offset={} [families={}, adapters={}, templates={}, blueprints={}]",
                    bundleVersion, publishId, configUpdatesTopic, offset,
                    families.size(), adapters.size(), templates.size(), blueprints.size());

            return new PublishResponse(
                    publishId,
                    bundleVersion,
                    configUpdatesTopic,
                    offset,
                    "PUBLISHED",
                    actor,
                    publishedAt,
                    families.size(),
                    adapters.size(),
                    templates.size(),
                    blueprints.size(),
                    summary);
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            summary.put("transport", "KAFKA");
            summary.put("error", ex.getMessage());
            try {
                repository.insertPublishAudit(publishId, bundleVersion, actor, publishedAt, null, "FAILED", summary);
            } catch (Exception auditEx) {
                log.warn("Failed to record FAILED publish audit row for {}: {}", publishId, auditEx.getMessage());
            }
            throw new IllegalStateException("Failed to publish config bundle to Kafka topic " + configUpdatesTopic + ": " + ex.getMessage(), ex);
        }
    }

    // -------------------------------------------------------------------------
    // Idempotent Starter YAML Seeder (`config/`)
    // -------------------------------------------------------------------------

    public Map<String, Object> seedFromConfiguredDirectory(boolean forceNewVersions) {
        return seedFromYamlDirectory(resolveDefaultConfigDirectory(), forceNewVersions);
    }

    public Map<String, Object> seedFromYamlDirectory(Path rootDir, boolean forceNewVersions) {
        Map<String, Object> report = new LinkedHashMap<>();
        List<String> warnings = new ArrayList<>();

        if (rootDir == null || !Files.isDirectory(rootDir)) {
            report.put("status", "SKIPPED");
            report.put("reason", "Config directory not found: " + (rootDir != null ? rootDir : "<default>"));
            report.put("familiesSeeded", 0);
            report.put("adaptersSeeded", 0);
            report.put("templatesSeeded", 0);
            report.put("blueprintsSeeded", 0);
            report.put("skippedExisting", 0);
            report.put("warnings", warnings);
            return report;
        }

        int familiesSeeded = 0;
        int adaptersSeeded = 0;
        int templatesSeeded = 0;
        int blueprintsSeeded = 0;
        int skippedExisting = 0;

        // 1. Taxonomy (`taxonomy/*.yaml`)
        for (Path yamlFile : listYamlFiles(rootDir.resolve("taxonomy"))) {
            JsonNode doc = readYaml(yamlFile, warnings);
            if (doc != null && doc.has("families") && doc.get("families").isArray()) {
                for (JsonNode family : doc.get("families")) {
                    String familyId = family.path("familyId").asText("");
                    if (familyId.isBlank() || !family.has("orderTypes")) {
                        continue;
                    }
                    for (JsonNode ot : family.get("orderTypes")) {
                        String orderType = ot.path("orderType").asText("");
                        if (orderType.isBlank()) {
                            continue;
                        }
                        String desc = ot.path("displayName").asText(family.path("displayName").asText(""));
                        repository.upsertOrderFamily(new OrderFamilyRecord(orderType, familyId, desc, null));
                        familiesSeeded++;
                    }
                }
            }
        }

        // 2. Event Adapters (`adapters/*.yaml` — supports single adapter & EVENT_ADAPTER_BUNDLE)
        for (Path yamlFile : listYamlFiles(rootDir.resolve("adapters"))) {
            JsonNode doc = readYaml(yamlFile, warnings);
            if (doc == null) {
                continue;
            }
            List<JsonNode> adapterNodes = new ArrayList<>();
            if (doc.has("adapters") && doc.get("adapters").isArray()) {
                doc.get("adapters").forEach(adapterNodes::add);
            } else if (doc.hasNonNull("adapterId")) {
                adapterNodes.add(doc);
            }
            for (JsonNode adapterNode : adapterNodes) {
                String adapterId = adapterNode.path("adapterId").asText("");
                String sourceTopic = adapterNode.path("sourceTopic").asText("");
                if (adapterId.isBlank() || sourceTopic.isBlank()) {
                    warnings.add("Skipping adapter without adapterId/sourceTopic in " + yamlFile.getFileName());
                    continue;
                }
                if (!forceNewVersions && repository.existsActiveAdapter(adapterId)) {
                    skippedExisting++;
                    continue;
                }
                repository.createNewAdapterVersion(
                        new EventAdapterRequest(adapterId, sourceTopic, adapterNode, "yaml-seed"));
                adaptersSeeded++;
            }
        }

        // 3. Milestone Templates (`templates/*.yaml`)
        for (Path yamlFile : listYamlFiles(rootDir.resolve("templates"))) {
            JsonNode doc = readYaml(yamlFile, warnings);
            if (doc == null) {
                continue;
            }
            List<JsonNode> templateNodes = new ArrayList<>();
            if (doc.has("templates") && doc.get("templates").isArray()) {
                doc.get("templates").forEach(templateNodes::add);
            } else if (doc.hasNonNull("templateId")) {
                templateNodes.add(doc);
            }
            for (JsonNode tmpl : templateNodes) {
                String templateId = tmpl.path("templateId").asText("");
                String displayName = tmpl.path("defaultDisplayName").asText(templateId);
                String domain = tmpl.path("domain").asText("GENERAL");
                if (templateId.isBlank()) {
                    continue;
                }
                if (!forceNewVersions && repository.existsActiveTemplate(templateId)) {
                    skippedExisting++;
                    continue;
                }
                repository.createNewTemplateVersion(
                        new MilestoneTemplateRequest(templateId, displayName, domain, tmpl, "yaml-seed"));
                templatesSeeded++;
            }
        }

        // 4. Journey Blueprints (`blueprints/*.yaml`)
        for (Path yamlFile : listYamlFiles(rootDir.resolve("blueprints"))) {
            JsonNode doc = readYaml(yamlFile, warnings);
            if (doc == null) {
                continue;
            }
            List<JsonNode> bpNodes = new ArrayList<>();
            if (doc.has("blueprints") && doc.get("blueprints").isArray()) {
                doc.get("blueprints").forEach(bpNodes::add);
            } else if (doc.hasNonNull("blueprintId")) {
                bpNodes.add(doc);
            }
            for (JsonNode bp : bpNodes) {
                String blueprintId = bp.path("blueprintId").asText("");
                String orderType = bp.path("orderType").asText("");
                String entityLevel = bp.path("entityLevel").asText("ORDER");
                String itemType = bp.path("itemType").asText(null);
                if (blueprintId.isBlank() || orderType.isBlank()) {
                    warnings.add("Skipping blueprint without blueprintId/orderType in " + yamlFile.getFileName());
                    continue;
                }
                if (!forceNewVersions && repository.existsActiveBlueprint(blueprintId)) {
                    skippedExisting++;
                    continue;
                }
                repository.createNewBlueprintVersion(
                        new JourneyBlueprintRequest(blueprintId, entityLevel, orderType, itemType, bp, "yaml-seed"));
                blueprintsSeeded++;
            }
        }

        report.put("status", "SEEDED");
        report.put("configDir", rootDir.toAbsolutePath().normalize().toString());
        report.put("familiesSeeded", familiesSeeded);
        report.put("adaptersSeeded", adaptersSeeded);
        report.put("templatesSeeded", templatesSeeded);
        report.put("blueprintsSeeded", blueprintsSeeded);
        report.put("skippedExisting", skippedExisting);
        report.put("warnings", warnings);
        return report;
    }

    private Path resolveDefaultConfigDirectory() {
        if (defaultConfigDir != null && Files.isDirectory(defaultConfigDir)) {
            return defaultConfigDir;
        }
        Path local = Path.of("config");
        if (Files.isDirectory(local)) {
            return local.toAbsolutePath().normalize();
        }
        Path repoRoot = Path.of("..", "..", "config");
        if (Files.isDirectory(repoRoot)) {
            return repoRoot.toAbsolutePath().normalize();
        }
        Path containerPath = Path.of("/app/config");
        if (Files.isDirectory(containerPath)) {
            return containerPath;
        }
        return null;
    }

    private List<Path> listYamlFiles(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        Path fileName = p.getFileName();
                        if (fileName == null) {
                            return false;
                        }
                        String name = fileName.toString().toLowerCase(Locale.ROOT);
                        return name.endsWith(".yaml") || name.endsWith(".yml");
                    })
                    .sorted(Comparator.comparing(p -> {
                        Path fileName = p.getFileName();
                        return fileName == null ? "" : fileName.toString();
                    }))
                    .toList();
        } catch (IOException e) {
            log.warn("Unable to list YAML files in {}: {}", dir, e.getMessage());
            return List.of();
        }
    }

    private JsonNode readYaml(Path file, List<String> warnings) {
        try {
            return yamlMapper.readTree(file.toFile());
        } catch (IOException e) {
            warnings.add("Failed to parse YAML " + file.getFileName() + ": " + e.getMessage());
            return null;
        }
    }
}
