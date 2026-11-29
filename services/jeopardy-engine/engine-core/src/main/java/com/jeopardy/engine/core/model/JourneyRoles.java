package com.jeopardy.engine.core.model;

import java.util.Locale;

/**
 * Classifies an entity as a customer order (the order the customer submitted, or one of its line items) or a
 * companion order (created by the business for a customer order), and resolves the customer order it belongs to.
 *
 * <p>Same rule as the API's {@code JourneyService} and the {@code V2__journey_role.sql} backfill:
 * COMPANION if the entity's workflow declares {@code linkedOrderConfig.workflowRole} LINKED_COMPANION /
 * CHANGE_SUPPLEMENTAL, or its journey id ({@code JRN-<parent order>}) points at a different root order than its
 * own key; otherwise CUSTOMER. Analytics count only CUSTOMER rows as order volume.
 */
public final class JourneyRoles {

    public static final String CUSTOMER = "CUSTOMER";
    public static final String COMPANION = "COMPANION";

    /** role plus the customer order the entity belongs to (null for a companion whose parent is unknown). */
    public record Classification(String role, String anchorOrderId) {
    }

    private JourneyRoles() {
    }

    public static Classification classify(String entityKey, String journeyId, String workflowRole) {
        String ownRoot = rootOf(entityKey);
        String journeyRoot = journeyRoot(journeyId);
        boolean linkedToOtherOrder = journeyRoot != null && !journeyRoot.equals(ownRoot);
        boolean companionByConfig = isCompanionWorkflowRole(workflowRole);
        if (linkedToOtherOrder) {
            return new Classification(COMPANION, journeyRoot);
        }
        if (companionByConfig) {
            return new Classification(COMPANION, null);
        }
        return new Classification(CUSTOMER, ownRoot.isEmpty() ? null : ownRoot);
    }

    public static boolean isCompanionWorkflowRole(String workflowRole) {
        if (workflowRole == null) {
            return false;
        }
        String r = workflowRole.trim().toUpperCase(Locale.ROOT);
        return "LINKED_COMPANION".equals(r) || "CHANGE_SUPPLEMENTAL".equals(r);
    }

    static String journeyRoot(String journeyId) {
        if (journeyId == null || journeyId.isBlank()) {
            return null;
        }
        String j = journeyId.trim();
        String root = rootOf(j.startsWith("JRN-") ? j.substring(4) : j);
        return root.isEmpty() ? null : root;
    }

    static String rootOf(String key) {
        if (key == null) {
            return "";
        }
        int colon = key.indexOf(':');
        return colon > 0 ? key.substring(0, colon) : key;
    }
}
