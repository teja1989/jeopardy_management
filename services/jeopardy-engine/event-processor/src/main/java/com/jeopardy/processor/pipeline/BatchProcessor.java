package com.jeopardy.processor.pipeline;

import com.jeopardy.engine.core.adapter.EventAdapter;
import com.jeopardy.engine.core.adapter.EventIds;
import com.jeopardy.engine.core.model.CanonicalEvent;
import com.jeopardy.engine.core.model.CanonicalEventCodec;
import com.jeopardy.engine.core.model.JourneyKeys;
import com.jeopardy.engine.core.model.RawKafkaMessage;
import com.jeopardy.engine.store.DeadLetterStore;
import com.jeopardy.engine.store.DeadLetterStore.DeadLetter;
import com.jeopardy.engine.store.DeadLetterStore.Stage;
import com.jeopardy.engine.store.ProcessRegistryStore;
import com.jeopardy.engine.store.archive.ArchiveProgressStore;
import com.jeopardy.engine.store.lanes.LaneDefinition;
import com.jeopardy.engine.store.lanes.LaneStatsStore;
import com.jeopardy.processor.archive.RawBatch;
import com.jeopardy.processor.archive.RawRow;
import com.jeopardy.processor.ops.ProcessorMetrics;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The journey path for one batch of one lane (spec 003, FR-010 to FR-017). One instance per consumer thread.
 *
 * <p>Order of work, which is the commit rule: adapt every record, assign ids and journey keys, then write registry
 * links and dead letters, then publish and wait for every acknowledgement. Only when {@link #process} returns may the
 * caller commit the batch's offsets; if it throws, nothing may be committed and the same records are processed again.
 * The raw rows it returns go to the archive after the commit, off this thread.
 */
public final class BatchProcessor {

    private static final Logger LOG = LoggerFactory.getLogger(BatchProcessor.class);

    /** Everything a processor shares with the rest of the app. */
    public record Context(JourneyKeyResolver resolver, ProcessRegistryStore registry, DeadLetterStore deadLetters,
                          LaneStatsStore stats, ArchiveProgressStore archiveProgress, CanonicalPublisher publisher,
                          BundleHolder bundles, ProcessorMetrics metrics, Clock clock, int maxCanonicalBytes,
                          com.jeopardy.engine.store.engine.ActivityStore activity,
                          com.jeopardy.engine.store.lanes.FlowStatsStore flow) {
    }

    /** What the caller does after committing: hand these to the archive. */
    public record Result(List<RawBatch> rawBatches, int published, int parked) {
    }

    private final Context ctx;
    private final EventAdapter adapter = new EventAdapter();
    private final Set<String> startedPartitions = new HashSet<>();
    private int adapterVersion = -1;

    public BatchProcessor(Context ctx) {
        this.ctx = ctx;
    }

    public Result process(LaneDefinition lane, List<RecordIn> records) {
        refreshAdapter();
        if (!adapter.registry().hasAdapterForTopic(lane.topic())) {
            // Without its adapter a record can't be mapped or redacted. Fail the batch (nothing is committed) rather
            // than archive unredacted payloads; the lane manager stops the lane until the adapter is published again.
            throw new MissingAdapterException(lane.topic());
        }
        boolean live = lane.mode() == LaneDefinition.Mode.LIVE;
        // 003/FR-019: events no workflow needs are counted (MEASURE) or stopped here (ENFORCE)
        LaneDefinition.Relevance filter = lane.relevance() == null ? LaneDefinition.Relevance.MEASURE : lane.relevance();
        com.jeopardy.engine.core.engine.Relevance relevance = ctx.bundles().current().relevance();
        List<com.jeopardy.engine.store.engine.ActivityStore.Seen> untracked = new ArrayList<>();
        long now = ctx.clock().millis();
        Date nowDate = new Date(now);

        Map<String, Long> counters = new LinkedHashMap<>();
        Map<String, Long> steps = new HashMap<>(); // 003/FR-051: matches per step trigger, live lanes only
        List<OutgoingEvent> outgoing = new ArrayList<>();
        List<DeadLetter> letters = new ArrayList<>();
        List<ProcessRegistryStore.Entry> registrations = new ArrayList<>();
        List<Document> samples = new ArrayList<>();
        Map<Integer, List<RecordIn>> byPartition = new TreeMap<>();
        Map<Integer, List<RawRow>> rawByPartition = new TreeMap<>();

        for (RecordIn r : records) {
            byPartition.computeIfAbsent(r.partition(), p -> new ArrayList<>()).add(r);
            inc(counters, "records");
            EventAdapter.Outcome out = adapter.adapt(new RawKafkaMessage(r.topic(), r.value(), r.timestampMs(),
                    r.partition(), r.offset()));
            RawRow.forOutcome(lane.laneId(), lane.archiveNoise(), r, out).ifPresent(row -> raw(rawByPartition, r).add(row));
            if (out.isParseError()) {
                inc(counters, "parseErrors");
                letters.add(parseLetter(lane, r, out.parseError().getReason()));
                continue;
            }
            if (out.rawAudit() != null && out.rawAudit().isNoise()) {
                inc(counters, "noise");
                continue;
            }
            List<CanonicalEvent> events = new ArrayList<>(out.events());
            EventIds.assign(events, r.topic(), r.partition(), r.offset());
            for (CanonicalEvent ev : events) {
                inc(counters, "events");
                Resolution how = ctx.resolver().resolve(ev, registrations); // registers processes either way
                ctx.metrics().resolution(lane.laneId(), how, 1);
                com.jeopardy.engine.core.engine.Relevance.Verdict verdict = live || filter != LaneDefinition.Relevance.OFF
                        ? relevance.judge(ev) : null;
                if (live) {
                    for (String step : verdict.steps()) {
                        steps.merge(step, 1L, Long::sum);
                    }
                }
                com.jeopardy.engine.core.engine.Relevance.Reason why = filter == LaneDefinition.Relevance.OFF ? null
                        : verdict.reason();
                if (why != null) {
                    inc(counters, why.relevant() ? "needed" : "untracked");
                    inc(counters, "relevance_" + why.name());
                }
                boolean drop = filter == LaneDefinition.Relevance.ENFORCE && why != null && !why.relevant();
                if (drop) {
                    // archived above; the engine never needs it: keep only when its order last did something
                    inc(counters, "untrackedDropped");
                    if (how != Resolution.UNRESOLVED) {
                        untracked.add(new com.jeopardy.engine.store.engine.ActivityStore.Seen(ev.getEntityKey(),
                                JourneyKeys.of(ev), ev.getEventTimeMs()));
                    }
                    continue;
                }
                if (how == Resolution.UNRESOLVED) {
                    inc(counters, "unresolved");
                    samples.add(sample(ev, r));
                    letters.add(correlationLetter(lane, r, ev, now));
                    continue;
                }
                inc(counters, how == Resolution.BUSINESS_KEY ? "byBusinessKey" : "byProcessLookup");
                String json = CanonicalEventCodec.toJson(ev);
                int bytes = json.getBytes(StandardCharsets.UTF_8).length;
                if (bytes > ctx.maxCanonicalBytes()) {
                    inc(counters, "oversize");
                    letters.add(oversizeLetter(lane, r, ev, bytes));
                    continue;
                }
                outgoing.add(new OutgoingEvent(JourneyKeys.of(ev), ev.getEventId(), json, lane.laneId(), r.topic(),
                        r.partition(), r.offset()));
            }
        }

        try {
            // Durable side effects first; publish last; the caller commits only after all of it succeeded.
            ctx.registry().registerAll(registrations, nowDate);
            if (live) {
                for (Map.Entry<Integer, List<RecordIn>> p : byPartition.entrySet()) {
                    String key = lane.topic() + ":" + p.getKey();
                    if (!startedPartitions.contains(key)) {
                        ctx.archiveProgress().ensureStarted(lane.topic(), p.getKey(), p.getValue().get(0).offset(), nowDate);
                        startedPartitions.add(key);
                    }
                }
                ctx.deadLetters().parkAll(letters, nowDate);
                if (!untracked.isEmpty() && ctx.activity() != null) {
                    ctx.activity().recordAll(untracked); // one bulk write per batch, before the commit
                }
                ctx.publisher().publishAll(outgoing);
            }
        } catch (RuntimeException e) {
            ctx.resolver().invalidate(registrations);
            throw e;
        }

        recordStats(lane, counters, samples, nowDate, live ? outgoing.size() : 0, live ? letters : List.of());
        if (live) {
            recordFlow(lane, steps, counters, nowDate);
        }
        if (!live) {
            return new Result(List.of(), 0, 0);
        }
        List<RawBatch> batches = new ArrayList<>();
        byPartition.forEach((partition, recs) -> batches.add(new RawBatch(lane.laneId(), lane.topic(), partition,
                recs.get(0).offset(), recs.get(recs.size() - 1).offset(),
                rawByPartition.getOrDefault(partition, List.of()))));
        return new Result(batches, outgoing.size(), letters.size());
    }

    /** Forgets which partitions were started, after a rebalance or restart of this thread's consumer. */
    public void partitionsReassigned() {
        startedPartitions.clear();
    }

    private void refreshAdapter() {
        BundleHolder.Snapshot b = ctx.bundles().current();
        if (b.version() != adapterVersion && b.json() != null) {
            if (adapter.updateBundle(b.json())) {
                adapterVersion = b.version();
            }
        }
    }

    private void recordStats(LaneDefinition lane, Map<String, Long> counters, List<Document> samples, Date now,
                             int published, List<DeadLetter> letters) {
        ProcessorMetrics m = ctx.metrics();
        m.records(lane.laneId(), counters.getOrDefault("records", 0L));
        m.noise(lane.laneId(), counters.getOrDefault("noise", 0L));
        m.published(lane.laneId(), published);
        counters.forEach((k, v) -> {
            if (k.startsWith("relevance_")) {
                m.relevance(lane.laneId(), k.substring("relevance_".length()), v);
            }
        });
        m.untrackedDropped(lane.laneId(), counters.getOrDefault("untrackedDropped", 0L));
        letters.stream().map(l -> l.stage().name()).distinct().forEach(stage ->
                m.deadLetters(lane.laneId(), stage, letters.stream().filter(l -> l.stage().name().equals(stage)).count()));
        try {
            ctx.stats().record(lane.laneId(), counters, samples.size() > LaneStatsStore.MAX_SAMPLES
                    ? samples.subList(samples.size() - LaneStatsStore.MAX_SAMPLES, samples.size()) : samples, now);
        } catch (RuntimeException e) {
            // Stats are a report, not data: never fail (and so re-process) a committed-ready batch for them.
            LOG.warn("Lane stats not recorded for {}: {}", lane.laneId(), e.getMessage());
        }
    }

    /** 003/FR-051: hourly counts for the tracking-break alarms; a report, so a failure never fails the batch. */
    private void recordFlow(LaneDefinition lane, Map<String, Long> steps, Map<String, Long> counters, Date now) {
        if (ctx.flow() == null) {
            return;
        }
        try {
            ctx.flow().record(now.toInstant(), steps, lane.laneId(), counters.getOrDefault("needed", 0L),
                    counters.getOrDefault("untracked", 0L));
        } catch (RuntimeException e) {
            LOG.warn("Flow stats not recorded for {}: {}", lane.laneId(), e.getMessage());
        }
    }

    private static List<RawRow> raw(Map<Integer, List<RawRow>> m, RecordIn r) {
        return m.computeIfAbsent(r.partition(), p -> new ArrayList<>());
    }

    private static void inc(Map<String, Long> counters, String key) {
        counters.merge(key, 1L, Long::sum);
    }

    private static Document sample(CanonicalEvent ev, RecordIn r) {
        Document d = new Document("eventId", ev.getEventId()).append("position", EventIds.position(r.topic(), r.partition(), r.offset()));
        if (ev.getProcessInstanceId() != null) {
            d.append("processInstanceId", ev.getProcessInstanceId());
        }
        if (ev.getParentProcessInstanceId() != null) {
            d.append("parentProcessInstanceId", ev.getParentProcessInstanceId());
        }
        if (ev.getProcessDefinitionKey() != null) {
            d.append("processDefinitionKey", ev.getProcessDefinitionKey());
        }
        return d;
    }

    private static DeadLetter parseLetter(LaneDefinition lane, RecordIn r, String reason) {
        byte[] bytes = r.value() == null ? new byte[0] : r.value().getBytes(StandardCharsets.UTF_8);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("payloadBytes", bytes.length);
        details.put("sha256", sha256(bytes));
        return new DeadLetter(DeadLetter.idOf(r.topic(), r.partition(), r.offset()), Stage.PARSE,
                sanitize(reason == null ? "unparseable" : reason), r.topic(), r.partition(), r.offset(), null, null,
                null, lane.laneId(), null, details);
    }

    private static DeadLetter correlationLetter(LaneDefinition lane, RecordIn r, CanonicalEvent ev, long now) {
        Map<String, Object> details = new LinkedHashMap<>();
        putIf(details, "processInstanceId", ev.getProcessInstanceId());
        putIf(details, "parentProcessInstanceId", ev.getParentProcessInstanceId());
        String reason = ev.getProcessInstanceId() == null && ev.getParentProcessInstanceId() == null
                ? "no entity key and no process ids to look up"
                : "parent process not known yet";
        return new DeadLetter(letterId(r, ev), Stage.CORRELATION, reason, r.topic(), r.partition(), r.offset(),
                ev.getProcessDefinitionKey(), ev.getEventId(), new Date(now + lane.correlationRetryMinutes() * 60_000L),
                lane.laneId(), CanonicalEventCodec.toJson(ev), details);
    }

    private static DeadLetter oversizeLetter(LaneDefinition lane, RecordIn r, CanonicalEvent ev, int bytes) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("canonicalBytes", bytes);
        putIf(details, "entityKey", ev.getEntityKey());
        return new DeadLetter(letterId(r, ev), Stage.MAPPING, "canonical event too large: " + bytes + " bytes",
                r.topic(), r.partition(), r.offset(), ev.getProcessDefinitionKey(), ev.getEventId(), null,
                lane.laneId(), null, details);
    }

    /** One letter per event: a record can yield several events, and each is retried on its own. */
    private static String letterId(RecordIn r, CanonicalEvent ev) {
        return DeadLetter.idOf(r.topic(), r.partition(), r.offset()) + "/" + ev.getEventId();
    }

    private static void putIf(Map<String, Object> m, String k, String v) {
        if (v != null && !v.isBlank()) {
            m.put(k, v);
        }
    }

    /**
     * Parser messages can quote pieces of the payload ("Unrecognized token 'jane@example.com'"), which can't be
     * redacted; keep the kind of error only.
     */
    static String sanitize(String reason) {
        String s = reason.replaceAll("'[^']*'", "'…'").replaceAll("\"[^\"]*\"", "\"…\"");
        return s.length() > 300 ? s.substring(0, 300) + "..." : s;
    }

    /** The lane's topic has no adapter in the active bundle. */
    public static final class MissingAdapterException extends IllegalStateException {
        public MissingAdapterException(String topic) {
            super("no adapter for topic " + topic + " in the active config bundle");
        }
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
