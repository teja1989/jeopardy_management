package com.jeopardy.console.journeys;

import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry;
import com.jeopardy.engine.core.engine.EngineFixtures;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class EtaEstimatorTest {

    static final CompiledBlueprintRegistry.BlueprintSpec BP = CompiledBlueprintRegistry.parse(
                    EngineFixtures.buildTestBundle(1, "Fraud", "2m", "4m", "6m", "5m", "10m", "1h"))
            .resolveBlueprint("SALES_UPGRADE", "HANDSET_SHIP_TO_HOME", "ORDER_ITEM", "ORDER_ITEM");
    static final long NOW = 1_800_000_000_000L;

    static Document view(String runningStep, long startedAt) {
        List<Document> ms = new ArrayList<>();
        boolean before = true;
        for (CompiledBlueprintRegistry.StepSpec s : BP.getSteps()) {
            Document m = new Document("milestoneId", s.getStepId());
            if (s.getStepId().equals(runningStep)) {
                m.append("status", "IN_PROGRESS").append("startedAt", new Date(startedAt));
                before = false;
            } else if (before) {
                m.append("status", "COMPLETED").append("startedAt", new Date(startedAt - 60_000)).append("completedAt", new Date(startedAt));
            } else {
                m.append("status", "PENDING");
            }
            ms.add(m);
        }
        return new Document("_id", "ORD-1:ITM-1").append("milestones", ms);
    }

    @Test
    @DisplayName("005/FR-080 estimated completion counts the remaining steps: never before now, an overdue step ends now, a later start moves it later")
    void remainingSteps() {
        assertThat(BP).isNotNull();
        String second = BP.getSteps().get(1).getStepId();
        long expected = EtaEstimator.durations(BP.getSteps().get(1))[0];

        Instant[] longAgo = EtaEstimator.estimate(view(second, NOW - 86_400_000L), BP, NOW);
        assertThat(longAgo[0]).as("an estimate is never in the past (the old one predated the item)").isAfterOrEqualTo(Instant.ofEpochMilli(NOW));

        Instant[] justStarted = EtaEstimator.estimate(view(second, NOW), BP, NOW);
        long tenDays = 10L * 86_400_000L;
        Instant[] startedLater = EtaEstimator.estimate(view(second, NOW + tenDays), BP, NOW);
        assertThat(startedLater[0]).as("once a step is on the longest path, a later start moves the estimate with it")
                .isAfterOrEqualTo(Instant.ofEpochMilli(NOW + tenDays + expected));
        assertThat(startedLater[0]).isAfter(justStarted[0]);
        assertThat(justStarted[0]).as("the remaining steps add up after the running one")
                .isAfterOrEqualTo(Instant.ofEpochMilli(NOW + expected));
        assertThat(longAgo[0]).as("overdue: the running step counts as ending now, so less remains than for a fresh start")
                .isBefore(justStarted[0].plusMillis(1));
        for (Instant[] e : List.of(longAgo, justStarted, startedLater)) {
            assertThat(e[1]).as("P90 is never before P50").isAfterOrEqualTo(e[0]);
        }
    }
}
