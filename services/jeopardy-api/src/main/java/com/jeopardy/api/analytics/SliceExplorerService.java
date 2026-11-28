package com.jeopardy.api.analytics;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.jeopardy.api.common.ClickHouseCircuitBreaker;
import jakarta.annotation.PreDestroy;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Zero-Extra-Storage Multi-Dimension Slice-and-Dice & Facets Service.
 *
 * <p>Uses existing partitioned PostgreSQL {@code tracked_entities} indexes (with partition
 * pruning on {@code created_at >= :from AND created_at <= :to}) + columnar ClickHouse
 * {@code milestone_telemetry} (reading only the single projected dimension column +
 * {@code duration_ms}) to slice by ANY field without duplicating tables or inflating storage.
 */
@Service
public class SliceExplorerService {

    private static final Logger log = LoggerFactory.getLogger(SliceExplorerService.class);
    private static final String FACETS_CACHE_KEY = "default";
    private static final long SLICE_CACHE_TTL_MS = 10_000L;
    private static final int MAX_SLICE_CACHE_ENTRIES = 200;
    private static final long CH_QUERY_TIMEOUT_MS = 2_500L;
    private static final AtomicInteger THREAD_SEQ = new AtomicInteger(1);

    /** Strict allowlist of native PostgreSQL/ClickHouse columns safe for dynamic GROUP BY. */
    private static final Set<String> NATIVE_SLICE_COLUMNS = Set.of(
            "order_type",
            "item_type",
            "order_family",
            "account_type",
            "channel",
            "region",
            "status",
            "entity_level");

    private final NamedParameterJdbcTemplate postgresJdbc;
    private final NamedParameterJdbcTemplate clickhouseJdbc;
    private final AnalyticsQueryBuilder queryBuilder;
    private final ClickHouseCircuitBreaker clickHouseCircuitBreaker;
    private final ExecutorService queryExecutor;

    private final Cache<String, AnalyticsFacetsResponse> facetsCache = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofSeconds(30))
            .maximumSize(16)
            .build();
    private final ConcurrentHashMap<String, CachedSlice> sliceCache = new ConcurrentHashMap<>();

    private record CachedSlice(SliceBreakdownResponse value, long expiresAtMs) {}

    @Autowired
    public SliceExplorerService(
            @Qualifier("postgresJdbc") NamedParameterJdbcTemplate postgresJdbc,
            @Qualifier("clickhouseJdbc") NamedParameterJdbcTemplate clickhouseJdbc,
            AnalyticsQueryBuilder queryBuilder,
            ClickHouseCircuitBreaker clickHouseCircuitBreaker) {
        this.postgresJdbc = postgresJdbc;
        this.clickhouseJdbc = clickhouseJdbc;
        this.queryBuilder = queryBuilder;
        this.clickHouseCircuitBreaker = clickHouseCircuitBreaker != null
                ? clickHouseCircuitBreaker
                : new ClickHouseCircuitBreaker();
        this.queryExecutor = Executors.newFixedThreadPool(8, r -> {
            Thread t = new Thread(r, "jeopardy-slice-" + THREAD_SEQ.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
    }

    public SliceExplorerService(
            @Qualifier("postgresJdbc") NamedParameterJdbcTemplate postgresJdbc,
            @Qualifier("clickhouseJdbc") NamedParameterJdbcTemplate clickhouseJdbc,
            AnalyticsQueryBuilder queryBuilder) {
        this(postgresJdbc, clickhouseJdbc, queryBuilder, new ClickHouseCircuitBreaker());
    }

    @PreDestroy
    public void shutdownExecutor() {
        queryExecutor.shutdownNow();
    }

    /**
     * Returns live distinct facet values (30s TTL Caffeine cache -> ~0ms repeat latency).
     */
    public AnalyticsFacetsResponse getFacets(boolean forceRefresh) {
        if (!forceRefresh) {
            AnalyticsFacetsResponse cached = facetsCache.getIfPresent(FACETS_CACHE_KEY);
            if (cached != null) {
                return cached;
            }
        }

        long startNs = System.nanoTime();
        CompletableFuture<List<String>> orderFamiliesFuture = CompletableFuture.supplyAsync(
                () -> queryDistinctNonBlank("order_family", 40), queryExecutor);
        CompletableFuture<List<String>> orderTypesFuture = CompletableFuture.supplyAsync(
                () -> queryDistinctNonBlank("order_type", 80), queryExecutor);
        CompletableFuture<List<String>> itemTypesFuture = CompletableFuture.supplyAsync(
                () -> queryDistinctNonBlank("item_type", 100), queryExecutor);
        CompletableFuture<List<String>> accountTypesFuture = CompletableFuture.supplyAsync(
                () -> queryDistinctNonBlank("account_type", 30), queryExecutor);
        CompletableFuture<List<String>> channelsFuture = CompletableFuture.supplyAsync(
                () -> queryDistinctNonBlank("channel", 30), queryExecutor);
        CompletableFuture<List<String>> regionsFuture = CompletableFuture.supplyAsync(
                () -> queryDistinctNonBlank("region", 40), queryExecutor);
        CompletableFuture<List<String>> statusesFuture = CompletableFuture.supplyAsync(
                () -> queryDistinctNonBlank("status", 20), queryExecutor);
        CompletableFuture<List<String>> topAttrKeysFuture = CompletableFuture.supplyAsync(
                () -> queryTopAttributeKeys(20), queryExecutor);
        CompletableFuture<List<AnalyticsFacetsResponse.MilestoneFacet>> milestonesFuture = CompletableFuture.supplyAsync(
                () -> queryMilestoneFacets(100), queryExecutor);

        List<String> orderFamilies = orderFamiliesFuture.join();
        List<String> orderTypes = orderTypesFuture.join();
        List<String> itemTypes = itemTypesFuture.join();
        List<String> accountTypes = accountTypesFuture.join();
        List<String> channels = channelsFuture.join();
        List<String> regions = regionsFuture.join();
        List<String> statuses = statusesFuture.join();
        List<String> customAttrKeys = topAttrKeysFuture.join().stream()
                .filter(k -> !isInternalAttributeKey(k))
                .toList();
        List<AnalyticsFacetsResponse.MilestoneFacet> milestones = milestonesFuture.join();

        // Build strictly data-driven availableDimensions:
        // - Only include native columns that actually have non-null data (e.g. omits Region if events lack region)
        // - Automatically promote populated custom JSONB attributes (e.g. SalesChannel, donor_carrier)
        List<AnalyticsFacetsResponse.DimensionDescriptor> availableDims = new ArrayList<>();
        addNativeDimIfPopulated(availableDims, "item_type", "Item Type", itemTypes);
        addNativeDimIfPopulated(availableDims, "order_type", "Order Type", orderTypes);
        addNativeDimIfPopulated(availableDims, "channel", "Channel", channels);
        addNativeDimIfPopulated(availableDims, "region", "Region", regions);
        addNativeDimIfPopulated(availableDims, "account_type", "Account Type", accountTypes);
        addNativeDimIfPopulated(availableDims, "order_family", "Order Family", orderFamilies);
        addNativeDimIfPopulated(availableDims, "status", "Status", statuses);

        Map<String, List<String>> attrValuesByKey = querySampleValuesForAttributeKeys(
                customAttrKeys.stream().limit(10).toList(), 15);
        for (String attrKey : customAttrKeys) {
            List<String> vals = attrValuesByKey.getOrDefault(attrKey, List.of());
            availableDims.add(new AnalyticsFacetsResponse.DimensionDescriptor(
                    "dim:" + attrKey,
                    prettifyDimensionLabel(attrKey),
                    "attr",
                    vals.size(),
                    vals));
        }

        long queryMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
        AnalyticsFacetsResponse res = new AnalyticsFacetsResponse(
                Instant.now(),
                queryMs,
                orderFamilies,
                orderTypes,
                itemTypes,
                accountTypes,
                channels,
                regions,
                statuses,
                customAttrKeys,
                availableDims,
                milestones);
        facetsCache.put(FACETS_CACHE_KEY, res);
        return res;
    }

    /**
     * Slices orders & SLA health dynamically by ANY supported native column or
     * {@code dim:<attribute_key>} over an explicit calendar time range ({@code from}..{@code to}).
     */
    public SliceBreakdownResponse getSliceBreakdown(
            String rawGroupBy,
            Instant from,
            Instant to,
            Integer fallbackHours,
            String orderFamily,
            String orderType,
            String itemType,
            String accountType,
            String channel,
            String region,
            String status,
            Map<String, String> allQueryParams,
            int limit) {
        return getSliceBreakdown(rawGroupBy, from, to, fallbackHours, orderFamily, orderType, itemType,
                accountType, channel, region, status, allQueryParams, limit, JourneyScope.CUSTOMER);
    }

    /** Slice breakdown for one side of the customer-journey split (ADR-013); customer orders by default. */
    public SliceBreakdownResponse getSliceBreakdown(
            String rawGroupBy,
            Instant from,
            Instant to,
            Integer fallbackHours,
            String orderFamily,
            String orderType,
            String itemType,
            String accountType,
            String channel,
            String region,
            String status,
            Map<String, String> allQueryParams,
            int limit,
            JourneyScope scope) {
        final JourneyScope safeScope = scope != null ? scope : JourneyScope.CUSTOMER;

        long startNs = System.nanoTime();
        int safeLimit = Math.max(1, Math.min(limit, 100));
        String groupBy = normalizeAndValidateGroupBy(rawGroupBy);

        Instant safeTo = to != null ? to : Instant.now();
        int hrs = fallbackHours != null ? queryBuilder.validateHours(fallbackHours) : 24;
        Instant safeFrom = from != null ? from : safeTo.minusSeconds(hrs * 3600L);
        if (safeFrom.isAfter(safeTo)) {
            Instant swap = safeFrom;
            safeFrom = safeTo;
            safeTo = swap;
        }

        Map<String, String> dims = queryBuilder.extractAndValidateDimensions(allQueryParams);

        long nowMs = System.currentTimeMillis();
        String cacheKey = buildSliceCacheKey(
                groupBy, from, to, hrs, safeFrom, safeTo, orderFamily, orderType, itemType,
                accountType, channel, region, status, dims, safeLimit) + "|scope=" + safeScope;
        CachedSlice cached = sliceCache.get(cacheKey);
        if (cached != null && cached.expiresAtMs() > nowMs) {
            return cached.value();
        }

        // 1. Partition-Pruned PostgreSQL Aggregation (<10ms)
        MapSqlParameterSource pgParams = new MapSqlParameterSource()
                .addValue("fromTs", Timestamp.from(safeFrom))
                .addValue("toTs", Timestamp.from(safeTo))
                .addValue("limit", safeLimit);

        String pgSliceExpr = switch (groupBy) {
            case "order_type" -> "COALESCE(NULLIF(order_type, ''), 'UNSPECIFIED')";
            case "item_type" -> "COALESCE(NULLIF(item_type, ''), 'UNSPECIFIED')";
            case "order_family" -> "COALESCE(NULLIF(order_family, ''), 'UNSPECIFIED')";
            case "account_type" -> "COALESCE(NULLIF(account_type, ''), 'UNSPECIFIED')";
            case "channel" -> "COALESCE(NULLIF(channel, ''), 'UNSPECIFIED')";
            case "region" -> "COALESCE(NULLIF(region, ''), 'UNSPECIFIED')";
            case "status" -> "COALESCE(NULLIF(status, ''), 'UNSPECIFIED')";
            case "entity_level" -> "COALESCE(NULLIF(entity_level, ''), 'UNSPECIFIED')";
            default -> {
                String dimKey = groupBy.substring(4);
                pgParams.addValue("groupDimKey", dimKey);
                yield "COALESCE(NULLIF(attributes_jsonb ->> :groupDimKey, ''), 'UNSPECIFIED')";
            }
        };

        StringBuilder pgWhere = new StringBuilder(" WHERE created_at >= :fromTs AND created_at <= :toTs");
        appendPgEq(pgWhere, pgParams, "order_family", "orderFamily", orderFamily);
        appendPgEq(pgWhere, pgParams, "order_type", "orderType", orderType);
        appendPgEq(pgWhere, pgParams, "item_type", "itemType", itemType);
        appendPgEq(pgWhere, pgParams, "account_type", "accountType", accountType);
        appendPgEq(pgWhere, pgParams, "channel", "channel", channel);
        appendPgEq(pgWhere, pgParams, "region", "region", region);
        appendPgEq(pgWhere, pgParams, "journey_role", "journeyRole", safeScope.filterValue());
        if (status != null && !status.isBlank()) {
            String st = status.trim().toUpperCase(Locale.ROOT);
            if ("ATTENTION".equals(st)) {
                pgWhere.append(" AND (status IN ('WARNING', 'JEOPARDY', 'BREACHED', 'IN_FALLOUT') OR has_active_fallout = TRUE)");
            } else {
                pgWhere.append(" AND status = :status");
                pgParams.addValue("status", st);
            }
        }
        int dimIdx = 0;
        for (Map.Entry<String, String> e : dims.entrySet()) {
            pgWhere.append(" AND attributes_jsonb ->> :dimKey_").append(dimIdx)
                    .append(" = :dimVal_").append(dimIdx);
            pgParams.addValue("dimKey_" + dimIdx, e.getKey());
            pgParams.addValue("dimVal_" + dimIdx, e.getValue());
            dimIdx++;
        }

        String pgSql = """
                WITH dedup AS (
                    SELECT DISTINCT ON (entity_key)
                           entity_key, order_family, order_type, item_type,
                           account_type, channel, region, status, entity_level,
                           jeopardy_severity, has_active_fallout, attributes_jsonb
                    FROM tracked_entities
                """ + pgWhere + """
                    ORDER BY entity_key, last_event_time DESC, created_at DESC
                )
                SELECT\s""" + pgSliceExpr + """
                       AS slice_key,
                       COUNT(*) AS total_orders,
                       COUNT(*) FILTER (WHERE status IN ('IN_PROGRESS', 'WARNING', 'JEOPARDY', 'IN_FALLOUT', 'BREACHED')) AS live_open,
                       COUNT(*) FILTER (WHERE status = 'COMPLETED') AS completed_cnt,
                       COUNT(*) FILTER (WHERE status IN ('WARNING', 'JEOPARDY', 'BREACHED')
                                           OR jeopardy_severity IN ('WARNING', 'JEOPARDY', 'CRITICAL', 'BREACHED')) AS at_risk_cnt,
                       COUNT(*) FILTER (WHERE status = 'IN_FALLOUT' OR has_active_fallout = TRUE) AS fallout_cnt,
                       COUNT(*) FILTER (WHERE status = 'BREACHED') AS breached_cnt
                FROM dedup
                GROUP BY 1
                ORDER BY total_orders DESC, fallout_cnt DESC
                LIMIT :limit
                """;

        final Instant queryFrom = safeFrom;
        final Instant queryTo = safeTo;

        CompletableFuture<List<PgSliceAgg>> pgFuture = CompletableFuture.supplyAsync(
                () -> postgresJdbc.query(pgSql, pgParams, (rs, idx) -> new PgSliceAgg(
                        rs.getString("slice_key"),
                        rs.getLong("total_orders"),
                        rs.getLong("live_open"),
                        rs.getLong("completed_cnt"),
                        rs.getLong("at_risk_cnt"),
                        rs.getLong("fallout_cnt"),
                        rs.getLong("breached_cnt"))),
                queryExecutor);

        // 2. Optional ClickHouse Columnar Latency Enrichment in parallel (P50/P90 — zero extra storage!)
        boolean runClickHouse = !"status".equals(groupBy)
                && !"entity_level".equals(groupBy)
                && !clickHouseCircuitBreaker.isOpen();
        CompletableFuture<Map<String, ChLatencyAgg>> chFuture = runClickHouse
                ? CompletableFuture.supplyAsync(
                                () -> queryClickHouseLatencyBySlice(
                                        groupBy, queryFrom, queryTo, orderFamily, orderType, itemType,
                                        accountType, channel, region, dims, safeScope),
                                queryExecutor)
                        .orTimeout(CH_QUERY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                : null;

        List<PgSliceAgg> pgRows = joinUnwrapping(pgFuture);

        Map<String, ChLatencyAgg> chLatencyByKey = Map.of();
        boolean chEnriched = false;
        if (chFuture != null) {
            try {
                chLatencyByKey = chFuture.join();
                chEnriched = true;
            } catch (Exception ex) {
                chFuture.cancel(true);
                Throwable cause = ex instanceof CompletionException ce && ce.getCause() != null ? ce.getCause() : ex;
                clickHouseCircuitBreaker.trip();
                log.debug("ClickHouse slice latency enrichment skipped (circuit open for {}s): {}",
                        clickHouseCircuitBreaker.cooldownSeconds(), cause.getMessage());
            }
        }

        long grandTotal = pgRows.stream().mapToLong(PgSliceAgg::totalOrders).sum();
        long grandOpen = pgRows.stream().mapToLong(PgSliceAgg::liveOpen).sum();
        long grandCompleted = pgRows.stream().mapToLong(PgSliceAgg::completed).sum();
        long grandAtRisk = pgRows.stream().mapToLong(PgSliceAgg::atRisk).sum();
        long grandFallout = pgRows.stream().mapToLong(PgSliceAgg::fallout).sum();
        long grandBreached = pgRows.stream().mapToLong(PgSliceAgg::breached).sum();

        List<SliceBreakdownResponse.SliceRow> slices = new ArrayList<>(pgRows.size());
        for (PgSliceAgg row : pgRows) {
            double sharePct = grandTotal > 0 ? Math.round((row.totalOrders() * 1000.0) / grandTotal) / 10.0 : 0.0;
            double slaPct = row.totalOrders() > 0
                    ? Math.round(((row.totalOrders() - row.breached()) * 1000.0) / row.totalOrders()) / 10.0
                    : 100.0;
            ChLatencyAgg lat = chLatencyByKey.get(row.sliceKey());
            slices.add(new SliceBreakdownResponse.SliceRow(
                    row.sliceKey(),
                    row.totalOrders(),
                    row.liveOpen(),
                    row.completed(),
                    row.atRisk(),
                    row.fallout(),
                    row.breached(),
                    sharePct,
                    slaPct,
                    lat != null ? lat.p50Ms() : 0.0,
                    lat != null ? lat.p90Ms() : 0.0));
        }

        double overallSla = grandTotal > 0
                ? Math.round(((grandTotal - grandBreached) * 1000.0) / grandTotal) / 10.0
                : 100.0;

        Map<String, String> applied = new LinkedHashMap<>();
        if (orderFamily != null && !orderFamily.isBlank()) applied.put("orderFamily", orderFamily);
        if (orderType != null && !orderType.isBlank()) applied.put("orderType", orderType);
        if (itemType != null && !itemType.isBlank()) applied.put("itemType", itemType);
        if (accountType != null && !accountType.isBlank()) applied.put("accountType", accountType);
        if (channel != null && !channel.isBlank()) applied.put("channel", channel);
        if (region != null && !region.isBlank()) applied.put("region", region);
        if (status != null && !status.isBlank()) applied.put("status", status);
        dims.forEach((k, v) -> applied.put("dim." + k, v));

        long queryMs = Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
        String source = chEnriched
                ? "PG_PARTITION_PRUNED+CH_COLUMNAR_ZERO_STORAGE"
                : "PG_PARTITION_PRUNED";

        SliceBreakdownResponse response = new SliceBreakdownResponse(
                Instant.now(),
                groupBy,
                safeFrom,
                safeTo,
                queryMs,
                source,
                chEnriched,
                applied,
                new SliceBreakdownResponse.Totals(
                        grandTotal, grandOpen, grandCompleted, grandAtRisk,
                        grandFallout, grandBreached, overallSla),
                slices);
        putSliceCache(cacheKey, response, System.currentTimeMillis());
        return response;
    }

    /**
     * Validates and normalizes the {@code groupBy} parameter strictly against our
     * native column allowlist or {@code dim:<safe_key>}.
     */
    public String normalizeAndValidateGroupBy(String rawGroupBy) {
        if (rawGroupBy == null || rawGroupBy.isBlank()) {
            return "order_type";
        }
        String trimmed = rawGroupBy.trim();
        if (trimmed.startsWith("dim:")) {
            String key = trimmed.substring(4).trim();
            queryBuilder.validateDimensionKey(key);
            return "dim:" + key;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (NATIVE_SLICE_COLUMNS.contains(lower)) {
            return lower;
        }
        throw new IllegalArgumentException(
                "Unsupported groupBy '" + rawGroupBy + "'. Allowed: " + NATIVE_SLICE_COLUMNS + " or dim:<key>");
    }

    private Map<String, ChLatencyAgg> queryClickHouseLatencyBySlice(
            String groupBy,
            Instant from,
            Instant to,
            String orderFamily,
            String orderType,
            String itemType,
            String accountType,
            String channel,
            String region,
            Map<String, String> dims,
            JourneyScope scope) {

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("fromEpoch", from.getEpochSecond())
                .addValue("toEpoch", to.getEpochSecond());

        String chSliceExpr;
        if (groupBy.startsWith("dim:")) {
            String dk = groupBy.substring(4);
            chSliceExpr = "if(dimensions['" + dk + "'] = '', 'UNSPECIFIED', dimensions['" + dk + "'])";
        } else {
            chSliceExpr = "if(" + groupBy + " = '', 'UNSPECIFIED', toString(" + groupBy + "))";
        }

        StringBuilder where = new StringBuilder(
                " WHERE event_time >= toDateTime(:fromEpoch) AND event_time <= toDateTime(:toEpoch)");
        appendPgEq(where, params, "order_family", "orderFamily", orderFamily);
        appendPgEq(where, params, "order_type", "orderType", orderType);
        appendPgEq(where, params, "item_type", "itemType", itemType);
        appendPgEq(where, params, "account_type", "accountType", accountType);
        appendPgEq(where, params, "channel", "channel", channel);
        appendPgEq(where, params, "region", "region", region);
        appendPgEq(where, params, "journey_role", "journeyRole", scope != null ? scope.filterValue() : null);
        int idx = 0;
        for (Map.Entry<String, String> d : dims.entrySet()) {
            queryBuilder.validateDimensionKey(d.getKey());
            where.append(" AND dimensions['").append(d.getKey()).append("'] = :chDimVal_").append(idx);
            params.addValue("chDimVal_" + idx, d.getValue());
            idx++;
        }

        String sql = "SELECT " + chSliceExpr + " AS slice_key,"
                + " quantile(0.50)(duration_ms) AS p50_ms,"
                + " quantile(0.90)(duration_ms) AS p90_ms"
                + " FROM jeopardy.milestone_telemetry"
                + where
                + " GROUP BY slice_key";

        Map<String, ChLatencyAgg> map = new LinkedHashMap<>();
        clickhouseJdbc.query(sql, params, rs -> {
            String k = rs.getString("slice_key");
            if (k != null) {
                map.put(k, new ChLatencyAgg(
                        queryBuilder.sanitizeDouble(rs.getDouble("p50_ms")),
                        queryBuilder.sanitizeDouble(rs.getDouble("p90_ms"))));
            }
        });
        return map;
    }

    private List<String> queryDistinctNonBlank(String column, int limit) {
        String sql = switch (column) {
            case "order_family" -> "SELECT DISTINCT order_family FROM tracked_entities WHERE created_at >= NOW() - INTERVAL '30 days' AND order_family IS NOT NULL AND order_family <> '' ORDER BY 1 ASC LIMIT :lim";
            case "order_type" -> "SELECT DISTINCT order_type FROM tracked_entities WHERE created_at >= NOW() - INTERVAL '30 days' AND order_type IS NOT NULL AND order_type <> '' ORDER BY 1 ASC LIMIT :lim";
            case "item_type" -> "SELECT DISTINCT item_type FROM tracked_entities WHERE created_at >= NOW() - INTERVAL '30 days' AND item_type IS NOT NULL AND item_type <> '' ORDER BY 1 ASC LIMIT :lim";
            case "account_type" -> "SELECT DISTINCT account_type FROM tracked_entities WHERE created_at >= NOW() - INTERVAL '30 days' AND account_type IS NOT NULL AND account_type <> '' ORDER BY 1 ASC LIMIT :lim";
            case "channel" -> "SELECT DISTINCT channel FROM tracked_entities WHERE created_at >= NOW() - INTERVAL '30 days' AND channel IS NOT NULL AND channel <> '' ORDER BY 1 ASC LIMIT :lim";
            case "region" -> "SELECT DISTINCT region FROM tracked_entities WHERE created_at >= NOW() - INTERVAL '30 days' AND region IS NOT NULL AND region <> '' ORDER BY 1 ASC LIMIT :lim";
            case "status" -> "SELECT DISTINCT status FROM tracked_entities WHERE created_at >= NOW() - INTERVAL '30 days' AND status IS NOT NULL AND status <> '' ORDER BY 1 ASC LIMIT :lim";
            case "entity_level" -> "SELECT DISTINCT entity_level FROM tracked_entities WHERE created_at >= NOW() - INTERVAL '30 days' AND entity_level IS NOT NULL AND entity_level <> '' ORDER BY 1 ASC LIMIT :lim";
            default -> null;
        };
        if (sql == null) {
            return List.of();
        }
        try {
            return postgresJdbc.queryForList(sql, new MapSqlParameterSource("lim", limit), String.class);
        } catch (RuntimeException ex) {
            log.warn("Distinct facet lookup failed for column={}: {}", column, ex.getMessage());
            return List.of();
        }
    }

    private List<AnalyticsFacetsResponse.MilestoneFacet> queryMilestoneFacets(int limit) {
        String sql = """
                SELECT em.template_id,
                       COALESCE(NULLIF(TRIM(cmt.default_display_name), ''), MIN(em.display_name), em.template_id) AS display_name,
                       COALESCE(NULLIF(TRIM(cmt.domain), ''), 'ORDER') AS domain,
                       COUNT(*) FILTER (WHERE em.status IN ('IN_PROGRESS','WARNING','JEOPARDY','IN_FALLOUT','BREACHED','PAUSED')) AS active_cnt,
                       COUNT(*) AS total_cnt
                FROM entity_milestones em
                LEFT JOIN config_milestone_templates cmt
                  ON cmt.template_id = em.template_id AND cmt.is_active = TRUE
                WHERE em.created_at >= NOW() - INTERVAL '30 days'
                GROUP BY em.template_id, cmt.default_display_name, cmt.domain
                ORDER BY active_cnt DESC, total_cnt DESC, em.template_id ASC
                LIMIT :lim
                """;
        try {
            return postgresJdbc.query(sql, new MapSqlParameterSource("lim", limit), (rs, idx) ->
                    new AnalyticsFacetsResponse.MilestoneFacet(
                            rs.getString("template_id"),
                            rs.getString("display_name"),
                            rs.getString("domain"),
                            rs.getLong("active_cnt"),
                            rs.getLong("total_cnt")));
        } catch (RuntimeException ex) {
            log.warn("Milestone facet lookup failed: {}", ex.getMessage());
            return List.of();
        }
    }

    private List<String> queryTopAttributeKeys(int limit) {
        String sql = """
                SELECT k
                FROM (
                    SELECT attributes_jsonb
                    FROM tracked_entities
                    WHERE attributes_jsonb IS NOT NULL AND attributes_jsonb <> '{}'::jsonb
                    ORDER BY created_at DESC
                    LIMIT 300
                ) sample,
                LATERAL jsonb_object_keys(sample.attributes_jsonb) AS k
                GROUP BY k
                ORDER BY COUNT(*) DESC, k ASC
                LIMIT :lim
                """;
        try {
            return postgresJdbc.queryForList(sql, new MapSqlParameterSource("lim", limit), String.class);
        } catch (RuntimeException ex) {
            log.warn("Top attribute keys lookup failed: {}", ex.getMessage());
            return List.of();
        }
    }

    private Map<String, List<String>> querySampleValuesForAttributeKeys(List<String> keys, int maxPerKey) {
        if (keys == null || keys.isEmpty()) {
            return Map.of();
        }
        String sql = """
                SELECT kv.key AS attr_key, kv.value AS attr_val
                FROM (
                    SELECT attributes_jsonb
                    FROM tracked_entities
                    WHERE attributes_jsonb IS NOT NULL AND attributes_jsonb <> '{}'::jsonb
                    ORDER BY created_at DESC
                    LIMIT 400
                ) sample,
                LATERAL jsonb_each_text(sample.attributes_jsonb) AS kv(key, value)
                WHERE kv.key IN (:keys) AND kv.value IS NOT NULL AND kv.value <> ''
                GROUP BY kv.key, kv.value
                ORDER BY kv.key ASC, COUNT(*) DESC, kv.value ASC
                """;
        Map<String, List<String>> result = new LinkedHashMap<>();
        try {
            postgresJdbc.query(sql, new MapSqlParameterSource("keys", keys), rs -> {
                String k = rs.getString("attr_key");
                String v = rs.getString("attr_val");
                if (k != null && v != null && !v.isBlank()) {
                    List<String> list = result.computeIfAbsent(k, ignored -> new ArrayList<>());
                    if (list.size() < maxPerKey) {
                        list.add(v);
                    }
                }
            });
        } catch (RuntimeException ex) {
            log.warn("Sample attribute value lookup failed: {}", ex.getMessage());
        }
        return result;
    }

    private static void addNativeDimIfPopulated(
            List<AnalyticsFacetsResponse.DimensionDescriptor> out,
            String id,
            String label,
            List<String> values) {
        if (values != null && !values.isEmpty()) {
            out.add(new AnalyticsFacetsResponse.DimensionDescriptor(
                    id, label, "native", values.size(), values.stream().limit(25).toList()));
        }
    }

    static boolean isInternalAttributeKey(String key) {
        if (key == null || key.isBlank()) {
            return true;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        return lower.startsWith("fallout_recovery")
                || lower.equals("fallout_resolved_at")
                || lower.equals("fallout_recovered_at")
                || lower.equals("fallout_resolution_action")
                || lower.equals("total_fallout_count")
                || lower.equals("repeat_fallout_count")
                || lower.equals("total_fallout_duration_ms");
    }

    private void putSliceCache(String key, SliceBreakdownResponse value, long nowMs) {
        if (sliceCache.size() >= MAX_SLICE_CACHE_ENTRIES) {
            sliceCache.entrySet().removeIf(e -> e.getValue().expiresAtMs() <= nowMs);
            if (sliceCache.size() >= MAX_SLICE_CACHE_ENTRIES) {
                sliceCache.clear();
            }
        }
        sliceCache.put(key, new CachedSlice(value, nowMs + SLICE_CACHE_TTL_MS));
    }

    private static <T> T joinUnwrapping(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException ce) {
            if (ce.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw ce;
        }
    }

    private static String buildSliceCacheKey(
            String groupBy,
            Instant rawFrom,
            Instant rawTo,
            int hrs,
            Instant safeFrom,
            Instant safeTo,
            String orderFamily,
            String orderType,
            String itemType,
            String accountType,
            String channel,
            String region,
            String status,
            Map<String, String> dims,
            int limit) {
        String timeKey = (rawFrom == null && rawTo == null)
                ? "hrs=" + hrs
                : "range=" + safeFrom.getEpochSecond() + ".." + safeTo.getEpochSecond();
        StringBuilder sb = new StringBuilder();
        sb.append(groupBy).append('|').append(timeKey)
                .append('|').append(norm(orderFamily))
                .append('|').append(norm(orderType))
                .append('|').append(norm(itemType))
                .append('|').append(norm(accountType))
                .append('|').append(norm(channel))
                .append('|').append(norm(region))
                .append('|').append(norm(status))
                .append('|').append(limit);
        if (dims != null && !dims.isEmpty()) {
            TreeMap<String, String> sorted = new TreeMap<>(dims);
            sb.append('|');
            sorted.forEach((k, v) -> sb.append(k).append('=').append(v).append(','));
        }
        return sb.toString();
    }

    private static String norm(String val) {
        return val == null ? "" : val.trim();
    }

    static String prettifyDimensionLabel(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            return "";
        }
        // Split camelCase and snake_case into clean Title Case (e.g. SalesChannel -> Sales Channel)
        String spaced = rawKey
                .replaceAll("([a-z0-9])([A-Z])", "$1 $2")
                .replace('_', ' ')
                .replace('-', ' ')
                .trim();
        String[] parts = spaced.split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            if (p.length() <= 3 && p.equals(p.toUpperCase(Locale.ROOT))) {
                sb.append(p);
            } else {
                sb.append(Character.toUpperCase(p.charAt(0)))
                        .append(p.substring(1).toLowerCase(Locale.ROOT));
            }
        }
        return sb.toString();
    }

    private static void appendPgEq(
            StringBuilder where, MapSqlParameterSource params, String col, String paramName, String val) {
        if (val != null && !val.isBlank() && !"ALL".equalsIgnoreCase(val.trim())) {
            where.append(" AND ").append(col).append(" = :").append(paramName);
            params.addValue(paramName, val.trim());
        }
    }

    private record PgSliceAgg(
            String sliceKey,
            long totalOrders,
            long liveOpen,
            long completed,
            long atRisk,
            long fallout,
            long breached
    ) {}

    private record ChLatencyAgg(double p50Ms, double p90Ms) {}
}
