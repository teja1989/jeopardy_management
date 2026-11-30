package com.jeopardy.engine.store.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jeopardy.engine.core.adapter.CompiledAdapterRegistry;
import com.jeopardy.engine.core.engine.CompiledBlueprintRegistry;
import com.jeopardy.engine.core.engine.EntityState;
import com.jeopardy.engine.core.engine.JourneyEngine;
import com.jeopardy.engine.core.engine.JourneySnapshot;
import com.jeopardy.engine.core.engine.Relevance;
import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.RawKafkaMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 003/FR-019: dropping the events no workflow needs changes nothing the engine decides. The shipped configuration and
 * the 5-item scenario (order, items, trade-ins, every topic) run through the real adapters and the real engine twice:
 * once with every signal event, once with only the relevant ones. Every order, item and trade-in must end in exactly
 * the same state: status, every milestone's status and times, breach, closure, links.
 */
class RelevanceEquivalenceTest {

    static final Path REPO = Path.of("../../..");
    static final ObjectMapper JSON = new ObjectMapper();
    static final Instant BASE = Instant.parse("2026-11-01T08:00:00Z");

    record Run(Map<String, String> finalStates, int applied, Map<Relevance.Reason, Integer> reasons) {
    }

    private static Run run(String bundle, Predicate<CanonicalEvent> keep, Relevance relevance) throws Exception {
        CompiledAdapterRegistry adapters = CompiledAdapterRegistry.fromBundleJson(bundle);
        JourneyEngine engine = new JourneyEngine(bundle);
        Map<String, JourneySnapshot> snapshots = new HashMap<>();
        Map<String, String[]> byProcess = new HashMap<>(); // processInstanceId -> {entityKey, level}
        Map<String, String> parentOf = new HashMap<>();
        Map<Relevance.Reason, Integer> reasons = new EnumMap<>(Relevance.Reason.class);
        int applied = 0;
        List<JsonNode> events = new ArrayList<>();
        JSON.readTree(REPO.resolve("samples/scenarios/sales-5-items-tradein.json").toFile()).get("events").forEach(events::add);
        // Real processes run many tasks Jeopardy does not track: next to every task event, the same process also runs
        // an untracked task (started and completed), as it would in production
        List<JsonNode> untracked = new ArrayList<>();
        for (JsonNode e : events) {
            JsonNode p = e.get("payload");
            if (p.hasNonNull("activityId") && p.path("eventType").asText().startsWith("ACTIVITY_")) {
                for (String type : List.of("ACTIVITY_STARTED", "ACTIVITY_COMPLETED")) {
                    ObjectNode copy = (ObjectNode) e.deepCopy();
                    ((ObjectNode) copy.get("payload")).put("eventId", p.get("eventId").asText() + "-untracked-" + type)
                            .put("eventType", type).put("activityId", "task_internal_audit_" + p.get("activityId").asText())
                            .put("activityName", "internal audit");
                    untracked.add(copy);
                }
            }
        }
        events.addAll(untracked);
        events.sort(Comparator.comparingLong(e -> e.get("t").asLong()));
        long offset = 0;
        for (JsonNode e : events) {
            ObjectNode payload = (ObjectNode) e.get("payload").deepCopy();
            payload.put("eventTime", BASE.plusSeconds(e.get("t").asLong()).toString());
            List<CanonicalEvent> out = adapters.evaluate(new RawKafkaMessage(e.get("topic").asText(), payload.toString(),
                    BASE.toEpochMilli(), 0, offset++)).getCanonicalEvents();
            for (CanonicalEvent ev : out) {
                // the processor's order lookup, in memory: business key registers the process; others walk up parents
                String pid = ev.getProcessInstanceId();
                if (pid != null && ev.getParentProcessInstanceId() != null) {
                    parentOf.put(pid, ev.getParentProcessInstanceId());
                }
                if (!ev.isNeedsCorrelation() && ev.getEntityKey() != null) {
                    if (pid != null && ev.isRegisterInBpmnRegistry()) {
                        byProcess.put(pid, new String[]{ev.getEntityKey(), ev.getEntityLevel()});
                    }
                } else {
                    String p = pid;
                    String[] hit = null;
                    for (int depth = 0; p != null && hit == null && depth < 6; depth++) {
                        hit = byProcess.get(p);
                        p = parentOf.get(p);
                    }
                    if (hit == null) {
                        continue;
                    }
                    ev.setEntityKey(hit[0]);
                    ev.setEntityLevel(hit[1]);
                    ev.setNeedsCorrelation(false);
                    if (pid != null && ev.isRegisterInBpmnRegistry()) {
                        byProcess.put(pid, hit);
                    }
                }
                reasons.merge(relevance.why(ev), 1, Integer::sum);
                if (!keep.test(ev)) {
                    continue;
                }
                JourneySnapshot snap = snapshots.computeIfAbsent(ev.getEntityKey(), k -> new JourneySnapshot());
                engine.onEvent(snap, ev, BASE.toEpochMilli());
                applied++;
            }
        }
        Map<String, String> states = new TreeMap<>();
        snapshots.forEach((key, snap) -> states.put(key, describe(snap.state())));
        engine.close();
        return new Run(states, applied, reasons);
    }

    /** Everything users see about an entity, without the last-activity time (that is the heartbeat's job). */
    private static String describe(EntityState s) {
        StringBuilder b = new StringBuilder(s.getEntityStatus()).append(" closed=").append(s.getClosedAtMs())
                .append(" bp=").append(s.getBlueprintId()).append('@').append(s.getBlueprintVersion())
                .append(" journey=").append(s.getJourneyId()).append(" fallout=").append(s.isHasActiveFallout())
                .append(" links=").append(s.getRelatedLinks() == null ? 0 : s.getRelatedLinks().size());
        new TreeMap<>(s.getMilestones()).forEach((id, m) -> b.append("\n  ").append(id).append(' ').append(m.getStatus())
                .append(" start=").append(m.getStartedAtMs()).append(" done=").append(m.getCompletedAtMs())
                .append(" breached=").append(m.isBreached()).append(" warn=").append(m.getSlaWarningAtMs())
                .append(" breach=").append(m.getSlaBreachAtMs()));
        return b.toString();
    }

    @Test
    @DisplayName("003/FR-019 with only the relevant events every order, item and trade-in ends in exactly the same state")
    void droppingIrrelevantEventsChangesNothing() throws Exception {
        String bundle = ConfigBundleBuilder.build(REPO.resolve("config"), 1, "test").json();
        Relevance relevance = Relevance.of(CompiledBlueprintRegistry.parse(bundle));
        assertThat(relevance.triggerCount()).isPositive();

        Run all = run(bundle, ev -> true, relevance);
        Run relevantOnly = run(bundle, ev -> relevance.why(ev).relevant(), relevance);

        System.out.printf("relevance: %d signal events, %d needed (%s)%n", all.applied(), relevantOnly.applied(), all.reasons());
        assertThat(all.finalStates()).as("entities tracked").hasSize(11);
        assertThat(relevantOnly.finalStates()).isEqualTo(all.finalStates());
        assertThat(all.reasons().getOrDefault(Relevance.Reason.NONE, 0))
                .as("every untracked task event is dropped, and only those").isEqualTo(all.applied() - relevantOnly.applied()).isEqualTo(65);
    }
}
