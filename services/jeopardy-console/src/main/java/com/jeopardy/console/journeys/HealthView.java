package com.jeopardy.console.journeys;

import org.bson.Document;

/**
 * 004/FR-049 health as stored on {@code entity_views} by the engine, with the same rule applied to a view stored before
 * health existed (until {@code platform-tools views rebuild} adds it). A fallout never changes health.
 */
public final class HealthView {

    private HealthView() {
    }

    /** An order or item: its stored health, else from its status. */
    public static String entity(Document view) {
        String h = view.getString("health");
        if (h != null) {
            return h;
        }
        String st = view.getString("status") == null ? "" : view.getString("status");
        if ("COMPLETED".equals(st)) {
            return "COMPLETED";
        }
        if ("CANCELLED".equals(st)) {
            return "SKIPPED";
        }
        if (Boolean.TRUE.equals(view.getBoolean("breachedOpen")) || "BREACHED".equals(st)
                || Boolean.TRUE.equals(view.getBoolean("breachedLate"))) { // a missed SLA keeps a running order breached
            return "BREACHED";
        }
        if ("WARNING".equals(st) || "JEOPARDY".equals(st)) {
            return "AT_RISK";
        }
        return "ON_TRACK";
    }

    /** A milestone inside a view: its stored health, else from its status and SLA outcome. */
    public static String milestone(Document m) {
        String h = m.getString("health");
        if (h != null) {
            return h;
        }
        String st = m.getString("status") == null ? "PENDING" : m.getString("status");
        switch (st) {
            case "COMPLETED":
                return "COMPLETED";
            case "CANCELLED":
            case "SKIPPED":
                return "SKIPPED";
            default:
                break;
        }
        if ("BREACHED".equals(st) || "BREACHED_OPEN".equals(m.getString("slaOutcome"))) {
            return "BREACHED";
        }
        if ("PENDING".equals(st)) {
            return "NOT_STARTED";
        }
        if ("WARNING".equals(st) || "JEOPARDY".equals(st)) {
            return "AT_RISK";
        }
        return "ON_TRACK";
    }
}
