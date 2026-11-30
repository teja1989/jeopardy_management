package com.jeopardy.console.common;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.CountOptions;
import com.mongodb.client.model.Filters;
import org.bson.Document;
import org.bson.conversions.Bson;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Search that stays on indexes at production volume (005/FR-083). An unanchored or case-insensitive regex, or any
 * branch of an {@code $or} on an unindexed field, makes MongoDB read the whole collection; {@code entity_views} holds
 * 180 days of orders. So: identifiers match by <b>prefix</b> (an anchored, case-sensitive regex is an index range);
 * words match a <b>known value</b> of a low-cardinality field (order type, item type), resolved to an indexed
 * {@code $in}; counts stop at {@link #COUNT_CAP}; pages stop at {@link #MAX_OFFSET}.
 */
public final class IndexedSearch {

    /** Counts beyond this are reported as "more than" (the UI shows 10,000+). */
    public static final int COUNT_CAP = 10_000;
    /** Paging deeper than this means the filters are too broad: narrow them instead. */
    public static final int MAX_OFFSET = 10_000;

    private static final long VALUES_TTL_MS = 60_000;
    private static final Map<String, Object[]> VALUES = new ConcurrentHashMap<>();

    private IndexedSearch() {
    }

    /** An anchored, case-sensitive prefix: served by the field's index. */
    public static Bson prefix(String field, String value) {
        return Filters.regex(field, Pattern.compile("^" + Pattern.quote(value)));
    }

    /** The exact number of matches, or {@code COUNT_CAP + 1} when there are more (see {@link #capped}). */
    public static long count(MongoCollection<Document> c, Bson filter) {
        return c.countDocuments(filter, new CountOptions().limit(COUNT_CAP + 1));
    }

    public static boolean capped(long count) {
        return count > COUNT_CAP;
    }

    public static long shown(long count) {
        return Math.min(count, COUNT_CAP);
    }

    public static int offset(int requested) {
        if (requested > MAX_OFFSET) {
            throw new IllegalArgumentException("Results go " + MAX_OFFSET + " deep at most; narrow the filters");
        }
        return Math.max(0, requested);
    }

    /**
     * The values of {@code field} that contain {@code word}, ignoring case, read with {@code distinct} on the field's
     * index and cached for a minute. Only for low-cardinality fields (order type, item type, error code).
     */
    @SuppressWarnings("unchecked")
    public static List<String> valuesContaining(MongoCollection<Document> c, String field, String word) {
        String key = c.getNamespace().getFullName() + "|" + field;
        long now = System.currentTimeMillis();
        Object[] hit = VALUES.get(key);
        List<String> all;
        if (hit != null && now - (long) hit[0] < VALUES_TTL_MS) {
            all = (List<String>) hit[1];
        } else {
            all = c.distinct(field, String.class).into(new ArrayList<>());
            VALUES.put(key, new Object[]{now, all});
        }
        String w = word.toLowerCase(Locale.ROOT);
        String compact = w.replaceAll("[\\s_-]+", "");
        List<String> out = new ArrayList<>();
        for (String v : all) {
            if (v == null) {
                continue;
            }
            String lv = v.toLowerCase(Locale.ROOT);
            if (lv.contains(w) || lv.replaceAll("[\\s_-]+", "").contains(compact)) {
                out.add(v);
            }
        }
        return out;
    }

    /** Test hook: forget cached values. */
    public static void clearCache() {
        VALUES.clear();
    }
}
