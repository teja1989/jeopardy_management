package com.jeopardy.engine.core.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.InvalidPathException;
import com.jayway.jsonpath.JsonPath;

import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Milestone trigger paths (spec 003, FR-043; spec 004, FR-044). The engine never sees the source payload, so a trigger
 * on a nested path is resolved by the event processor, which has it, and carried on the canonical event as a
 * {@code matchFields} entry keyed by the path exactly as written in the workflow.
 *
 * <ul>
 *   <li>Standard fields ({@code $.eventType}, {@code $.status}, ...) and {@code dimensions.x} come from the canonical
 *       event itself.</li>
 *   <li>{@code $.a.b} reads the whole source event.</li>
 *   <li>{@code @.a} (alias {@code $.item.a}, as in adapters) reads the line item the event was fanned out for, so an
 *       item's trigger sees its own values, not the first item's.</li>
 * </ul>
 */
public final class TriggerPaths {

    /** Fields every canonical event carries; resolved by the engine without the payload. */
    public static final Set<String> STANDARD = Set.of("eventType", "activityId", "status", "errorCode",
            "processDefinitionKey", "domain", "orderType", "itemType", "sourceTopic");

    /** Longest value carried per path, so a trigger on a large object cannot bloat every event. */
    public static final int MAX_VALUE_LENGTH = 512;

    private static final ObjectMapper JSON = new ObjectMapper();

    private TriggerPaths() {
    }

    /** True when the processor must resolve this path from the source payload. */
    public static boolean needsPayload(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String p = path.trim();
        if (isItemScoped(p)) {
            return true;
        }
        if (!p.startsWith("$")) {
            return false; // a bare dimension name
        }
        String rest = p.startsWith("$.") ? p.substring(2) : p.substring(1);
        return !(STANDARD.contains(rest) || rest.startsWith("dimensions."));
    }

    public static boolean isItemScoped(String path) {
        String p = path.trim();
        return p.equals("@") || p.startsWith("@.") || p.startsWith("@[")
                || p.equals("$.item") || p.startsWith("$.item.") || p.startsWith("$.item[");
    }

    /** The path in the adapter's own syntax ({@code @.x} becomes {@code $.item.x}). */
    public static String toAdapterSyntax(String path) {
        String p = path.trim();
        if (p.equals("@")) {
            return "$.item";
        }
        if (p.startsWith("@")) {
            return "$.item" + p.substring(1);
        }
        return p;
    }

    /** Null when the path is usable, else why not (shown when a publish is refused). */
    public static String problem(String path) {
        if (path == null || path.isBlank()) {
            return "trigger path is empty";
        }
        if (!needsPayload(path)) {
            return null;
        }
        String adapterSyntax = toAdapterSyntax(path);
        String compilable = isItemScoped(path) ? "$" + adapterSyntax.substring("$.item".length()) : adapterSyntax;
        try {
            JsonPath.compile(compilable.isEmpty() ? "$" : compilable);
            return null;
        } catch (InvalidPathException | IllegalArgumentException e) {
            return "trigger path '" + path + "' is not a valid JSONPath: " + e.getMessage();
        }
    }

    /** Every trigger path in a config bundle that the processor must resolve. */
    public static Set<String> fromBundle(String bundleJson) {
        Set<String> out = new TreeSet<>();
        if (bundleJson == null || bundleJson.isBlank()) {
            return out;
        }
        try {
            collect(JSON.readTree(bundleJson), out);
        } catch (Exception ignored) {
            // an unreadable bundle is rejected by its own parser
        }
        return out;
    }

    /** All trigger paths in a bundle, standard or not (for validation). */
    public static void forEachPath(JsonNode node, java.util.function.Consumer<String> sink) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            JsonNode pred = node.get("predicate");
            if (pred != null && pred.isObject() && pred.hasNonNull("path")) {
                sink.accept(pred.get("path").asText());
            }
            Iterator<Map.Entry<String, JsonNode>> it = node.fields();
            while (it.hasNext()) {
                forEachPath(it.next().getValue(), sink);
            }
        } else if (node.isArray()) {
            for (JsonNode n : node) {
                forEachPath(n, sink);
            }
        }
    }

    private static void collect(JsonNode node, Set<String> out) {
        forEachPath(node, p -> {
            if (needsPayload(p)) {
                out.add(p.trim());
            }
        });
    }

    /** The carried value: a list's first element, scalars as text, objects as JSON; capped. */
    public static String valueOf(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof java.util.List<?> list) {
            if (list.isEmpty()) {
                return null;
            }
            v = list.get(0);
            if (v == null) {
                return null;
            }
        }
        String s;
        if (v instanceof Map<?, ?> || v instanceof java.util.Collection<?>) {
            try {
                s = JSON.writeValueAsString(v);
            } catch (Exception e) {
                s = String.valueOf(v);
            }
        } else {
            s = String.valueOf(v);
        }
        return s.length() > MAX_VALUE_LENGTH ? s.substring(0, MAX_VALUE_LENGTH) : s;
    }
}
