package com.jeopardy.engine.core.engine;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HealthTest {

    private static EntityState.MilestoneState ms(String status) {
        EntityState.MilestoneState m = new EntityState.MilestoneState();
        m.setStatus(status);
        return m;
    }

    @Test
    @DisplayName("004/FR-049 milestone health: four states plus Not started; a fallout keeps the SLA health")
    void milestoneHealth() {
        long now = 1_000_000L;
        assertEquals(Health.COMPLETED, Health.of(ms("COMPLETED"), now));
        EntityState.MilestoneState late = ms("COMPLETED");
        late.setBreached(true);
        assertEquals(Health.COMPLETED, Health.of(late, now), "completed late is Completed (with a late note)");
        assertEquals(Health.BREACHED, Health.of(ms("BREACHED"), now));
        assertEquals(Health.AT_RISK, Health.of(ms("WARNING"), now));
        assertEquals(Health.AT_RISK, Health.of(ms("JEOPARDY"), now));
        assertEquals(Health.ON_TRACK, Health.of(ms("IN_PROGRESS"), now));
        assertEquals(Health.ON_TRACK, Health.of(ms("PAUSED"), now));
        assertEquals(Health.NOT_STARTED, Health.of(ms("PENDING"), now));
        assertEquals(Health.SKIPPED, Health.of(ms("CANCELLED"), now));

        assertEquals(Health.ON_TRACK, Health.of(ms("IN_FALLOUT"), now), "fallout within its deadlines is on track");
        EntityState.MilestoneState fltRisk = ms("IN_FALLOUT");
        fltRisk.setRiskLevel("WARNING");
        assertEquals(Health.AT_RISK, Health.of(fltRisk, now), "fallout after the warning passed is at risk");
        EntityState.MilestoneState fltOld = ms("IN_FALLOUT");
        fltOld.setSlaWarningAtMs(now - 1);
        assertEquals(Health.AT_RISK, Health.of(fltOld, now), "state stored before riskLevel: the passed deadline decides");
        EntityState.MilestoneState fltBreached = ms("IN_FALLOUT");
        fltBreached.setBreached(true);
        assertEquals(Health.BREACHED, Health.of(fltBreached, now));
        EntityState.MilestoneState paused = ms("PAUSED");
        paused.setSlaWarningAtMs(now - 1);
        assertEquals(Health.ON_TRACK, Health.of(paused, now), "a paused clock does not run");
    }

    @Test
    @DisplayName("004/FR-049 order health: closed is Completed; otherwise the worst open milestone; late completed steps do not breach the order")
    void entityHealth() {
        assertEquals(Health.COMPLETED, Health.ofEntity("COMPLETED", List.of(Health.BREACHED)));
        assertEquals(Health.SKIPPED, Health.ofEntity("CANCELLED", List.of(Health.ON_TRACK)));
        assertEquals(Health.BREACHED, Health.ofEntity("IN_FALLOUT", List.of(Health.COMPLETED, Health.AT_RISK, Health.BREACHED)));
        assertEquals(Health.AT_RISK, Health.ofEntity("IN_FALLOUT", List.of(Health.COMPLETED, Health.AT_RISK, Health.NOT_STARTED)));
        assertEquals(Health.ON_TRACK, Health.ofEntity("IN_FALLOUT", List.of(Health.COMPLETED, Health.ON_TRACK)),
                "an order in fallout but within its deadlines is on track");
        assertEquals(Health.ON_TRACK, Health.ofEntity("IN_PROGRESS", List.of(Health.COMPLETED, Health.NOT_STARTED)),
                "between steps");
        assertEquals(Health.NOT_STARTED, Health.ofEntity("IN_PROGRESS", List.of(Health.NOT_STARTED, Health.NOT_STARTED)));
    }
}
