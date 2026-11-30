package com.jeopardy.console.analytics;

import com.jeopardy.console.journeys.JourneyScope;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.jeopardy.console.common.ClickHouseCircuitBreaker;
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

    private final LiveAnalytics live;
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
            LiveAnalytics live,
            @Qualifier("clickhouseJdbc") NamedParameterJdbcTemplate clickhouseJdbc,
            AnalyticsQueryBuilder queryBuilder,
            ClickHouseCircuitBreaker clickHouseCircuitBreaker) {
        this.live = live;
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

        // 1. Live counts from MongoDB entity_views (spec 005)
        final org.bson.conversions.Bson liveFilter = LiveAnalytics.entityFilter(safeFrom, safeTo, orderFamily, orderType,
                itemType, accountType, channel, region, status, dims, safeScope);
        final String liveGroupBy = groupBy;
        final int liveLimit = safeLimit;
        final Instant queryFrom = safeFrom;
        final Instant queryTo = safeTo;

        CompletableFuture<List<PgSliceAgg>> pgFuture = CompletableFuture.supplyAsync(
                () -> live.sliceAggregates(liveGroupBy, liveFilter, liveLimit).stream()
                        .map(r -> new PgSliceAgg(r.sliceKey(), r.totalOrders(), r.liveOpen(), r.completed(), r.atRisk(),
                                r.fallout(), r.breached()))
                        .toList(),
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
        try {
            return live.distinct(column, limit);
        } catch (RuntimeException ex) {
            log.warn("Distinct facet lookup failed for column={}: {}", column, ex.getMessage());
            return List.of();
        }
    }

    private List<AnalyticsFacetsResponse.MilestoneFacet> queryMilestoneFacets(int limit) {
        try {
            return live.milestoneFacets(limit);
        } catch (RuntimeException ex) {
            log.warn("Milestone facet lookup failed: {}", ex.getMessage());
            return List.of();
        }
    }

    private List<String> queryTopAttributeKeys(int limit) {
        try {
            return live.topAttributeKeys(limit);
        } catch (RuntimeException ex) {
            log.warn("Top attribute keys lookup failed: {}", ex.getMessage());
            return List.of();
        }
    }

    private Map<String, List<String>> querySampleValuesForAttributeKeys(List<String> keys, int maxPerKey) {
        if (keys == null || keys.isEmpty()) {
            return Map.of();
        }
        try {
            return live.sampleValues(keys, maxPerKey);
        } catch (RuntimeException ex) {
            log.warn("Sample attribute value lookup failed: {}", ex.getMessage());
            return Map.of();
        }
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
