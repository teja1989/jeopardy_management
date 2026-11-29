package com.jeopardy.engine.core.model;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class JourneyRolesTest {

    @Test
    void customerOrderAndItsItemsAreCustomerAnchoredToThemselves() {
        assertEquals(new JourneyRoles.Classification("CUSTOMER", "ORD-88412"),
                JourneyRoles.classify("ORD-88412", "JRN-ORD-88412", null));
        assertEquals(new JourneyRoles.Classification("CUSTOMER", "ORD-88412"),
                JourneyRoles.classify("ORD-88412:ITM-1", "JRN-ORD-88412", "PRIMARY_CUSTOMER"));
        assertEquals(new JourneyRoles.Classification("CUSTOMER", "ORD-1"),
                JourneyRoles.classify("ORD-1", null, null));
    }

    @Test
    void entityLinkedToAnotherOrdersJourneyIsCompanionOfThatOrder() {
        assertEquals(new JourneyRoles.Classification("COMPANION", "ORD-88412"),
                JourneyRoles.classify("INS-77301", "JRN-ORD-88412", null));
        assertEquals(new JourneyRoles.Classification("COMPANION", "ORD-88412"),
                JourneyRoles.classify("CHG-10294", "JRN-ORD-88412:ITM-1", "CHANGE_SUPPLEMENTAL"));
    }

    @Test
    void companionByWorkflowConfigWithUnknownParentHasNoAnchor() {
        JourneyRoles.Classification c = JourneyRoles.classify("INS-60101", "JRN-INS-60101", "LINKED_COMPANION");
        assertEquals("COMPANION", c.role());
        assertNull(c.anchorOrderId());
    }
}
