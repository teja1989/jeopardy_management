package com.jeopardy.engine.store.replay;

import com.jeopardy.engine.core.engine.EntityState;
import com.jeopardy.engine.core.engine.JourneySnapshot;
import com.jeopardy.engine.core.engine.TimerTable;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ReplayDiffTest {

    static Map<String, JourneySnapshot> one(String status, Long completedAt, Long breachAt) {
        EntityState s = new EntityState();
        s.setEntityStatus("COMPLETED");
        EntityState.MilestoneState m = new EntityState.MilestoneState();
        m.setMilestoneId("S7");
        m.setStatus(status);
        m.setCompletedAtMs(completedAt);
        m.setSlaBreachAtMs(breachAt);
        s.getMilestones().put("S7", m);
        return Map.of("ORD-1", new JourneySnapshot(s, new TimerTable()));
    }

    @Test
    @DisplayName("006/FR-003 a deadline that differs only on a milestone completed on both sides, with the same outcome, is not a change; an open one is")
    void deadlineNoiseOnCompletedMilestones() {
        Document noise = ReplayDiff.compute("ORD-1", one("COMPLETED", 1_000L, null), one("COMPLETED", 1_000L, 3_601_000L));
        assertThat(noise.getBoolean("changed")).as("instant close: live set no deadline, the rebuild did").isFalse();

        Document open = ReplayDiff.compute("ORD-1", one("IN_PROGRESS", null, 60_000L), one("IN_PROGRESS", null, 3_600_000L));
        assertThat(open.getBoolean("changed")).as("an open milestone's new deadline matters").isTrue();

        Document closed = ReplayDiff.compute("ORD-1", one("COMPLETED", 120_000L, 30_000L), one("COMPLETED", 120_000L, 3_600_000L));
        assertThat(closed.getBoolean("changed")).isTrue();
        assertThat(closed.getInteger("breachesClosed")).as("completed late under the wrong SLA, in time under the right one").isEqualTo(1);
        List<Document> ms = closed.getList("entities", Document.class).get(0).getList("milestones", Document.class);
        assertThat(ms.get(0).get("before", Document.class).getBoolean("breached")).isTrue();
    }
}
