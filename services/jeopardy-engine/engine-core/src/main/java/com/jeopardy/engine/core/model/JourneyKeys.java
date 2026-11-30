package com.jeopardy.engine.core.model;

/**
 * The journey key an event is re-keyed by (spec 003, FR-012): the root of its entity key, the part before the first
 * {@code :}. An order ({@code ORD-1}) and its items ({@code ORD-1:L1}) share a journey; a companion order (trade-in,
 * promo, change order) is its own journey, linked to its customer order by cross-order signals.
 *
 * <p>Deliberately needs no lookup: the same entity gets the same journey key on every topic, whether or not that
 * topic's payload carries a journey id or a link to the customer order.
 */
public final class JourneyKeys {

    private JourneyKeys() {
    }

    /** @return the journey key, or null when the event has no entity key yet (needs correlation). */
    public static String of(CanonicalEvent event) {
        return event == null ? null : ofEntityKey(event.getEntityKey());
    }

    public static String ofEntityKey(String entityKey) {
        if (entityKey == null || entityKey.isBlank()) {
            return null;
        }
        String root = JourneyRoles.rootOf(entityKey.trim());
        return root.isBlank() ? null : root;
    }
}
