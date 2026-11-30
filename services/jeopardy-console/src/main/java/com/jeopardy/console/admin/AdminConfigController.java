package com.jeopardy.console.admin;

import com.jeopardy.console.admin.dto.DryRunRequest;
import com.jeopardy.console.admin.dto.DryRunResponse;
import com.jeopardy.console.admin.dto.EventAdapterRecord;
import com.jeopardy.console.admin.dto.EventAdapterRequest;
import com.jeopardy.console.journeys.JourneyBlueprintRecord;
import com.jeopardy.console.admin.dto.JourneyBlueprintRequest;
import com.jeopardy.console.admin.dto.JsonSearchRequest;
import com.jeopardy.console.admin.dto.JsonSearchResponse;
import com.jeopardy.console.admin.dto.MilestoneTemplateRecord;
import com.jeopardy.console.admin.dto.MilestoneTemplateRequest;
import com.jeopardy.console.admin.dto.OrderFamilyRecord;
import com.jeopardy.console.admin.dto.PublishResponse;
import com.jeopardy.console.auth.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Workflow Studio (spec 005, FR-060/061): ADMIN only. Edits are saved to MongoDB, which takes precedence over the YAML
 * in config/; publishing validates the whole bundle and stores an audited publication. The actor is always the signed-in
 * user, never a value from the request.
 */
@Validated
@PreAuthorize("hasRole('ADMIN')")
@RestController
@RequestMapping("/api/v1/admin")
public class AdminConfigController {

    private final AdminConfigService adminConfigService;
    private final NestedJsonSearchService nestedJsonSearchService;
    private final ConfigDryRunService configDryRunService;

    public AdminConfigController(
            AdminConfigService adminConfigService,
            NestedJsonSearchService nestedJsonSearchService,
            ConfigDryRunService configDryRunService) {
        this.adminConfigService = adminConfigService;
        this.nestedJsonSearchService = nestedJsonSearchService;
        this.configDryRunService = configDryRunService;
    }

    // -------------------------------------------------------------------------
    // Order Families
    // -------------------------------------------------------------------------

    @GetMapping("/order-families")
    public List<OrderFamilyRecord> listOrderFamilies() {
        return adminConfigService.listOrderFamilies();
    }

    @PostMapping("/order-families")
    public OrderFamilyRecord upsertOrderFamily(@Valid @RequestBody OrderFamilyRecord request) {
        return adminConfigService.upsertOrderFamily(request);
    }

    @DeleteMapping("/order-families/{orderType}")
    public Map<String, Object> deleteOrderFamily(@PathVariable @NotBlank String orderType) {
        adminConfigService.deleteOrderFamily(orderType);
        return Map.of("orderType", orderType, "deleted", true);
    }

    // -------------------------------------------------------------------------
    // Block 1: Event Adapters
    // -------------------------------------------------------------------------

    @GetMapping("/adapters")
    public List<EventAdapterRecord> listActiveAdapters() {
        return adminConfigService.listActiveAdapters();
    }

    @PostMapping("/adapters")
    public ResponseEntity<EventAdapterRecord> createAdapterVersion(@Valid @RequestBody EventAdapterRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(adminConfigService.createAdapterVersion(request));
    }

    @GetMapping("/adapters/{adapterId}/versions")
    public List<EventAdapterRecord> listAdapterVersions(@PathVariable @NotBlank String adapterId) {
        return adminConfigService.listAdapterVersions(adapterId);
    }

    // -------------------------------------------------------------------------
    // Block 2: Reusable Milestone Templates
    // -------------------------------------------------------------------------

    @GetMapping("/templates")
    public List<MilestoneTemplateRecord> listActiveTemplates() {
        return adminConfigService.listActiveTemplates();
    }

    @PostMapping("/templates")
    public ResponseEntity<MilestoneTemplateRecord> createTemplateVersion(
            @Valid @RequestBody MilestoneTemplateRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(adminConfigService.createTemplateVersion(request));
    }

    @GetMapping("/templates/{templateId}/versions")
    public List<MilestoneTemplateRecord> listTemplateVersions(@PathVariable @NotBlank String templateId) {
        return adminConfigService.listTemplateVersions(templateId);
    }

    // -------------------------------------------------------------------------
    // Block 3: Journey Blueprints (Version-Pinned)
    // -------------------------------------------------------------------------

    @GetMapping("/blueprints")
    public List<JourneyBlueprintRecord> listActiveBlueprints(
            @RequestParam(name = "includeDisabled", required = false, defaultValue = "false") boolean includeDisabled) {
        return includeDisabled
                ? adminConfigService.listAllLatestBlueprints()
                : adminConfigService.listActiveBlueprints();
    }

    @PostMapping("/blueprints")
    public ResponseEntity<JourneyBlueprintRecord> createBlueprintVersion(
            @Valid @RequestBody JourneyBlueprintRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(adminConfigService.createBlueprintVersion(request));
    }

    @GetMapping("/blueprints/{blueprintId}/versions")
    public List<JourneyBlueprintRecord> listBlueprintVersions(@PathVariable @NotBlank String blueprintId) {
        return adminConfigService.listBlueprintVersions(blueprintId);
    }

    @PatchMapping("/blueprints/{blueprintId}/status")
    public AdminConfigService.BlueprintMutationResponse setBlueprintStatus(
            @PathVariable @NotBlank String blueprintId,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest request) {
        boolean active = parseBoolean(body != null ? body.get("active") : null, false);
        boolean publish = parseBoolean(body != null ? body.get("publish") : null, true);
        String actor = resolveActor("admin", request);
        return adminConfigService.setBlueprintActive(blueprintId, active, publish, actor);
    }

    @DeleteMapping("/blueprints/{blueprintId}")
    public AdminConfigService.BlueprintMutationResponse deleteBlueprint(
            @PathVariable @NotBlank String blueprintId,
            @RequestParam(name = "publish", required = false, defaultValue = "true") boolean publish,
            HttpServletRequest request) {
        String actor = resolveActor("admin", request);
        return adminConfigService.deleteBlueprint(blueprintId, publish, actor);
    }

    // -------------------------------------------------------------------------
    // Live Nested JSON Search & Compiled JsonPath Dry-Run
    // -------------------------------------------------------------------------

    @PostMapping("/json/search")
    public JsonSearchResponse searchNestedJson(@Valid @RequestBody JsonSearchRequest request) {
        return nestedJsonSearchService.search(request);
    }

    @PostMapping("/configs/dry-run")
    public DryRunResponse dryRunConfig(@Valid @RequestBody DryRunRequest request) {
        return configDryRunService.evaluate(request);
    }

    // -------------------------------------------------------------------------
    // Publish (audited) and YAML export
    // -------------------------------------------------------------------------

    @PostMapping("/configs/publish")
    public PublishResponse publishConfigs(
            @RequestParam(name = "publishedBy", required = false, defaultValue = "admin") String publishedBy,
            HttpServletRequest request) {
        String actor = resolveActor(publishedBy, request);
        return adminConfigService.publishActiveBundle(actor);
    }

    @GetMapping("/configs/publish/history")
    public List<PublishResponse> listPublishHistory(
            @RequestParam(name = "limit", required = false, defaultValue = "20") int limit) {
        return adminConfigService.listPublishHistory(limit);
    }

    /** The active studio configuration as YAML, to commit back to config/ in git. */
    @GetMapping(value = "/configs/export", produces = "application/yaml")
    public String exportYaml() {
        return adminConfigService.exportYaml();
    }

    private static String resolveActor(String ignored, HttpServletRequest request) {
        return CurrentUser.name();
    }

    private static boolean parseBoolean(Object value, boolean defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        return Boolean.parseBoolean(value.toString().trim());
    }
}
