# Implementation Plan: Event processor (Phase 2)

**Spec:** [spec.md](./spec.md) · **Date:** 2026-11-29

## Summary

`jeopardy-event-processor` is a Spring Boot app, a new module of the `jeopardy-engine` codebase. Each lane (one OMS topic) runs plain Kafka consumer threads. Each thread runs a synchronous loop:

1. poll;
2. adapt;
3. resolve the journey key;
4. publish;
5. store dead letters and registry links;
6. commit;
7. hand the raw rows to the archive queue.

Two background workers, both claimed with leases, retry correlation dead letters and re-archive gaps. A small CLI in `platform-tools` manages lanes, publishes config and backfills the archive.

```
OMS topic ─poll─► LaneWorker ─► BatchProcessor ─► publish (journey-events.v1, keyed by journey)
                                   │  adapt (EventAdapter)                      │
                                   │  ids (EventIds) + key (JourneyKeys)         ▼
                                   │  resolve (JourneyKeyResolver ◄─► process_registry)
                                   │  park (dead_letters)            commit offsets
                                   ▼
                          RawArchiveWriter (bounded queue, never blocks) ─► ClickHouse raw_events
                                   │ archive_progress / archive_gaps
                          ArchiveCatchUpWorker (assign + seek, no group) ─► ClickHouse
                          CorrelationRetryWorker (dead_letters RETRYING) ─► publish
```

## Technical context

| Item | Value |
|---|---|
| Language and framework | Java 21, Spring Boot 3.3.5 (web, actuator, security), Micrometer with Prometheus registry |
| Kafka | `kafka-clients` (version managed by Boot), TLS through `jeopardy-kafka-tls` |
| Storage | MongoDB 6.0 through `engine-store`; ClickHouse over HTTP (`java.net.http`, `JSONEachRow`) |
| Cache | Caffeine (process links) |
| Testing | JUnit 5, AssertJ, Testcontainers 1.21 (`apache/kafka:3.8.1`, `mongo:6.0`, `clickhouse/clickhouse-server:24.8-alpine`) |

## Constitution check

| Principle | How this phase complies |
|---|---|
| I. Zero silent data loss | Commit only after publish, dead letters and registry writes. Unresolved and oversize events are parked, never dropped. Archive gaps are recorded and re-filled, and expired ranges are reported. |
| II. One writer, idempotent | Deterministic event IDs; idempotent producer; leased retry and catch-up claims; ClickHouse deduplication tokens |
| III. Deterministic core | Adapting, ID assignment and journey keys are pure `engine-core` code, shared with replay |
| IV. Event time | Event time comes from the payload; ingest time is the Kafka timestamp, never the processor's clock |
| V. Configuration first | Lanes in MongoDB; adapters in the published bundle; no deploy to onboard a topic |
| VI. Spec-driven, test-first | Every FR and SC named in a test; mutation checks below |
| VII. Secure by default | Authenticated actuator; Vault secrets; no unredacted payload stored anywhere; a lane can't run without an adapter (redaction) |
| VIII. Easy to triage | Lane report, lane state in health, dead letters with position, `archive status` |
| IX. Simplicity | Plain consumer loop instead of listener containers; one consumer group; no Config Server; archive gaps derived from progress rather than failure logs |
| X. One vocabulary | Same canonical model and field names as the engine |

## Design decisions

1. **Plain `KafkaConsumer` loop, not Spring Kafka listener containers.** The commit rule (FR-016) and rewind-on-failure are explicit and testable in about 100 lines, and the team can read them. Spring is still used for config, actuator, security and Vault.
2. **Gaps are derived, not logged.**
   - The archive writer records "archived through" per partition. A write that doesn't continue from it records the hole as a gap.
   - This captures failed writes, dropped batches and batches lost in a crash with one rule.
   - Quiet partitions are covered by comparing the committed offset after 10 minutes.
3. **Manual backfill is data, not code.** The CLI inserts MANUAL gaps and the same worker fills them, so there's one path to test.
4. **Process links for every Flowable event.** The old correlator registered only processes marked `registerInBpmnRegistry`. Registering every child-to-parent link lets grandchildren resolve through the walk. Writes are batched and skipped when the cache already knows the link.
5. **Correlation retry schedule lives in the worker.** A claim takes a 60 s lease. After a failed attempt the worker sets the next time from the schedule, which needs one new `DeadLetterStore.reschedule`.
6. **PII stance.** Unparseable records can't be redacted, so only their position, size and hash are kept.

## Project structure

```text
services/jeopardy-engine/
  engine-core/   model/JourneyKeys, adapter/EventIds                                  (+ tests)
  engine-store/  ProcessRegistryStore (entity fields, resolve walk), DeadLetterStore (payload, reschedule),
                 lanes/ (LaneDefinition, TopicLaneStore, LaneStatsStore), archive/ (ArchiveProgressStore)
  event-processor/
    src/main/java/com/jeopardy/processor/
      EventProcessorApplication, config/ (ProcessorProperties, beans, security)
      lane/     LaneManager, LaneRunner, LaneWorker, LaneState
      pipeline/ BatchProcessor, JourneyKeyResolver, CanonicalPublisher, BundleHolder, RetrySchedule
      retry/    CorrelationRetryWorker
      archive/  RawArchiveWriter, ClickHouseRawEvents, ArchiveCatchUpWorker, RawRow
      ops/      LaneMetrics, LanesEndpoint, health indicators
    src/test/resources/samples/   synthetic OMS payloads + golden canonical events
db/mongo/schema.json              v3: topic_lanes, topic_lanes_history, lane_stats, archive_progress, archive_gaps
db/clickhouse/init.sql            raw_events: lane, source_partition, source_offset; dedup window
tools/platform-tools              lanes, config publish, archive commands
config/lanes.local.json, infra/kafka/create-topics.sh (local sample source topics), scripts/dev.sh
```

## Verification plan

- **Unit level:** `BatchProcessor` with fakes covers the commit rule, every outcome and shadow mode. Pure tests cover IDs and journey keys.
- **Integration (Testcontainers, real Kafka + MongoDB + ClickHouse):**
  - golden samples;
  - new lane at runtime;
  - kill mid-batch;
  - ClickHouse outage and catch-up;
  - grandchild before parent;
  - shadow lane.
- **Mutation checks** (each must make a test fail):
  - commit before publish;
  - event ID based on the batch index;
  - archive write on the journey thread;
  - skipping the gap record on a non-contiguous write;
  - a resolver that erases a journey key.
- **Real stack:** `dev.sh up && dev.sh lanes && dev.sh processor && dev.sh produce`, then check the canonical events on the topic and the raw rows in ClickHouse.
