# Feature Specification: Event processor (Phase 2)

**Feature:** `003-event-processor` · **Created:** 2026-11-29 · **Status:** In review
**Design:** [ADR-016](../../docs/architecture/adr-016-jeopardy-engine-v2.md) · **Constitution:** [v1.0.0](../../.specify/memory/constitution.md) · **Builds on:** [001](../001-platform-foundation/), [002](../002-engine-core-data-model/)

**Input:**
- Build `jeopardy-event-processor`: read every OMS topic through config-driven lanes.
- Archive the raw payload to ClickHouse.
- Find each event's journey key and publish a compact canonical event to `jeopardy.journey-events.v1`.
- Park failures as dead letters.
- Lose nothing. Onboarding a topic must not need a code change, build or restart.

**Decisions taken before writing (asked and answered):**
- **Lane definitions** live in a MongoDB collection (`topic_lanes`), not in a config server. The app re-reads them, and a CLI applies them from a file kept in git.
- **Adapter mappings** stay in the published config bundle. A CLI publishes it from the `config/` YAML files until the console takes over in spec 005.
- **One consumer group per topic.** ClickHouse is off the journey path:
  - If ClickHouse is down, journeys keep flowing and the archive skips.
  - The skipped ranges are recorded automatically and re-archived automatically once ClickHouse is back, by direct partition reads with no consumer group.
  - A manual command can re-archive any range.
- **Unresolved journey keys** are parked and retried automatically (2 s, 5 s, 15 s, then backoff up to 30 minutes), then left for triage.
- **Shadow mode per lane:** a real topic can be measured (how many events resolve, and how) before anything is published.
- **Samples are synthetic for now:**
  - an order with several items;
  - a companion order;
  - Flowable `ACTIVITY_STARTED`/`ACTIVITY_COMPLETED` with variables and metadata;
  - a child process seen before its parent.

  Real topics replace them by config only.

## User scenarios and testing

### User story 1: onboard an OMS topic with config only (priority P1)

A platform engineer adds a topic without a code change or a restart. They define a lane, publish the topic's adapter mapping, check it in shadow mode, then switch it live.

**Why P1:** you have 8 topics today and more coming, and partition counts vary.

**Independent test:** add a lane and an adapter to a running processor and observe canonical events on `jeopardy.journey-events.v1`.

**Acceptance scenarios**
1. **Given** a running processor, **when** a new lane and its adapter are published, **then** events from that topic are published within 60 seconds, with no restart.
2. **Given** a lane in SHADOW mode, **when** events arrive, **then** nothing is published or parked. The lane report shows how many events resolved by business key, by process lookup, or not at all, with sample IDs of unresolved events.
3. **Given** an invalid lane definition (unknown mode, duplicate topic, too many consumers), **when** it is applied, **then** it is rejected with the reason, and running lanes are untouched.
4. **Given** a lane whose topic has no adapter in the published bundle, **when** the processor refreshes, **then** the lane does not start, is reported as ERROR with that reason, and starts by itself once the adapter is published.
5. **Given** a lane is disabled or its settings change, **when** the processor refreshes, **then** the lane stops cleanly or restarts with the new settings. Its current batch is committed first.

### User story 2: every event reaches its journey, exactly identifiable (priority P1)

Each OMS record becomes zero or more canonical events, keyed by journey, with stable IDs. A crash, a redelivery or a rebalance never loses an event or changes its ID.

**Independent test:** run the synthetic samples through a real Kafka, kill an instance mid-batch, and compare the output with golden files.

**Acceptance scenarios**
1. **Given** each synthetic sample, **when** processed, **then** the published canonical events equal the golden file: entity keys, journey key, event ID, event type and fields.
2. **Given** an order event with three items, **when** processed, **then** four canonical events are published, all with the order's journey key and each with a distinct event ID.
3. **Given** a trade-in order seen on the order topic (linked to its customer order) and again on the fulfilment topic (no link), **when** processed, **then** both events get the same journey key, the trade-in's own order. Its link to the customer order is kept on the event.
4. **Given** an instance killed after publishing but before committing, **when** the batch is redelivered, **then** the same event IDs are published again (the engine discards the repeats in spec 004), and none is missing.
5. **Given** a canonical event over the size limit, or an unparseable record, **when** processed, **then** it is parked as a dead letter with its source position and reason, and the lane keeps going.

### User story 3: Flowable sub-process events find their customer order (priority P1)

Flowable child and grandchild processes carry only `processInstanceId` and `parentProcessInstanceId`. The processor places them under the right journey, even when the child's events arrive before the parent's.

**Independent test:** publish a grandchild activity event, then the parent's event, and observe automatic resolution.

**Acceptance scenarios**
1. **Given** a parent process registered with a journey, **when** a child or grandchild event arrives, **then** it is published under the parent's journey key and entity.
2. **Given** a child event arriving before its parent, **when** processed, **then** it is parked RETRYING. Once the parent's event has been processed, a retry publishes it and marks the letter RESOLVED, with no manual step.
3. **Given** a child whose parent never arrives, **when** the lane's retry window (default 30 minutes) passes, **then** the letter becomes PARKED for triage.
4. **Given** a known process-to-journey mapping, **when** a later event carries no journey key, **then** the mapping is never erased.

### User story 4: raw payload archive that heals itself (priority P2)

Every consumed record's redacted payload lands in ClickHouse with its source position. A ClickHouse outage never slows the journey path, and the archive fills its own gaps afterwards.

**Independent test:** stop ClickHouse while events flow, then start it again.

**Acceptance scenarios**
1. **Given** ClickHouse is down, **when** events arrive, **then** canonical events are still published at normal latency, and the app stays healthy.
2. **Given** ClickHouse comes back, **when** the catch-up worker runs, **then** every record consumed during the outage is archived, without manual action and without a second consumer group.
3. **Given** a partition that goes quiet during the outage, **when** 10 minutes pass after ClickHouse is back, **then** its trailing range is also recorded and re-archived.
4. **Given** an operator runs `archive backfill` for a time range, **when** the worker runs, **then** that range is re-archived through the same path, and `archive status` shows it.
5. **Given** a gap older than the topic's retention, **when** caught up, **then** the records that still exist are archived, and the rest are reported as expired, never silently skipped.

### Edge cases
- **A record with no `eventId` in its payload** gets `topic:partition:offset` as its event ID, which stays stable across redelivery.
- **One record producing several events for the same entity** gets a numeric suffix (`|2`, `|3`).
- **A topic deleted or not yet created:** the lane reports ERROR and retries. Other lanes are unaffected.
- **MongoDB unavailable:** batches are not committed. The lane backs off and retries the same records; nothing is skipped.
- **MSK unavailable for publishing:** same as MongoDB; no commit, retry the same records.
- **A rebalance during an archive write** can store the same raw row twice. Readers deduplicate by source position (`LIMIT 1 BY source_topic, source_partition, source_offset`). Correctness never depends on raw rows being unique.
- **An unparseable record** can't be redacted. Its raw content is never copied to MongoDB or ClickHouse, only its position, reason, size and SHA-256. The original stays in MSK for the topic's retention.

## Requirements

### Functional requirements

**Lanes**
- **FR-001:** A lane MUST be a document in `topic_lanes`, validated before it is stored. It has these fields:

  | Field | Rule |
  |---|---|
  | `laneId` | `[a-z0-9-]{3,40}` |
  | `topic` | unique across lanes |
  | `enabled` | true or false |
  | `mode` | `LIVE` or `SHADOW` |
  | `consumers` | 1–64 |
  | `maxPollRecords` | 1–5,000 |
  | `maxFetchBytes` | 1–64 MB |
  | `startFrom` | `latest` or `earliest` |
  | `archiveNoise` | true or false |
  | `correlationRetryMinutes` | 1–1,440 |

  An invalid lane MUST be rejected with every reason.
- **FR-002:** The processor MUST re-read lanes every `laneRefresh` (default 30 s), without a restart:
  - start new enabled lanes;
  - restart lanes whose revision changed;
  - stop disabled or removed lanes.

  A lane stops only after its current batch is committed.
- **FR-003:** Each lane MUST consume with its own consumer group, `<groupPrefix><laneId>` (default prefix `jeopardy-ep-`).
  - Each instance runs `min(consumers, partition count)` threads, with the partition count read from Kafka.
  - A missing topic or adapter puts the lane in ERROR, retried on every refresh.
- **FR-004:** Every lane change MUST be recorded in `topic_lanes_history` with the revision, the old and new definition, who made it and when.
- **FR-005:** A SHADOW lane MUST:
  - adapt and resolve exactly as LIVE does, and register process links;
  - never publish, park dead letters or archive;
  - record its outcomes in `lane_stats`.
- **FR-006:** `lane_stats` MUST count, per lane: records, noise, events, resolved by business key, resolved by process lookup, unresolved, parse errors and oversize. It MUST keep the last 20 unresolved samples, with identifiers only (event ID, process instance, parent, position).

**Journey path**
- **FR-010:** Records MUST be adapted with the topic's adapter from the latest published bundle. A new bundle is picked up within `bundleRefresh` (default 30 s); an invalid bundle keeps the previous one (002/FR-004).
- **FR-011:** Event IDs MUST be deterministic:
  - Base: the payload's event ID, otherwise `topic:partition:offset`.
  - When one record yields several events: `base|entityKey`, plus `|n` for repeats of the same entity.
- **FR-012:** The journey key MUST be the root of the entity key (the part before the first `:`), so an order and its items share a journey. The same entity gets the same journey key from every topic, with no lookup.
  - A companion order (trade-in, promo, change order) is its own journey.
  - Its link to the customer order travels on the event (journey ID, related links) and reaches the other journey as a cross-order signal (spec 004).
  - See research.md for why.
- **FR-013:** Events needing correlation MUST be resolved:
  - Order of lookup: a bounded cache, then `process_registry` (own process first, then a parent walk up to depth 6).
  - Every Flowable event with both process IDs MUST register its parent link. Events with a business key MUST register their journey key, entity key and level.
  - A known journey key is never erased (002/FR-027).
- **FR-014:** An unresolved event in a LIVE lane MUST be parked as a CORRELATION dead letter in RETRYING state, holding its compact canonical event.
  - Retries come within a second of parking, then after 2 s, 5 s, 15 s, 30 s, 1, 2, 5, 10 minutes, then every 10 minutes until `correlationRetryMinutes`.
  - A retry that resolves it publishes it and marks the letter RESOLVED. Expired letters become PARKED.
  - Claims use leases, so each letter is retried by one instance at a time.
- **FR-015:** Canonical events MUST be published without the raw payload, keyed by journey key, with headers for source topic, partition, offset and lane. The producer is idempotent with `acks=all`. An event over `maxCanonicalBytes` (default 900 KB) MUST be parked as a MAPPING dead letter (PARKED).
- **FR-016:** Source offsets MUST be committed only after every publish in the batch is acknowledged and every dead letter and registry write is stored. On any failure the lane MUST NOT commit. It rewinds to the batch start, backs off (up to 30 s) and retries the same records.
- **FR-017:** A parse error MUST be parked as a PARSE dead letter (PARKED) with position, reason, payload size and SHA-256, and no payload content.
- **FR-018:** For each untracked event a lane stops (FR-019), the processor MUST keep only when its order or item last did something: `entity_activity` (`_id` entity key, `journeyKey`, `lastActivityAt`, latest event time, never moved back, expires 30 days after), written as one unordered bulk write per batch before the offsets are committed. The stuck-order rule (005) counts it as activity, so an order busy on untracked tasks between milestones is not called stuck.
- **FR-019:** The processor MUST send the engine only the signal events a workflow needs: those matching a start, complete or fail trigger of any milestone template in any published configuration (the registry the engine builds), plus, whatever the workflows say, fallouts, failures the adapter detected, cancellations, and process start, completion and cancellation (they make orders and items visible as soon as their process starts). Everything else is untracked. Per lane, `relevance` decides what happens to untracked events: `MEASURE` (default) counts them (`needed`, `untracked`, per reason, in lane stats and metrics) and still sends them; `ENFORCE` stops them after the order lookup (so they still register their process) and after archiving (the raw archive keeps every signal event); `OFF` does neither. With no workflow loaded nothing is untracked. Dropping untracked events MUST NOT change any order's, item's or trade-in's resulting state. *(Added 2026-11-30: millions of OMS events a day, most of them tasks no milestone tracks, were stored in MongoDB and cost an engine transaction each, for nothing users see.)*
- **FR-051:** On live lanes (not shadow), the processor MUST count, per clock hour (UTC), the events matching each milestone template's start trigger and complete trigger (`templateId|START`, `templateId|COMPLETE`; an event can count for several), and each lane's signal events that a workflow needs or not (`needed`, `untracked`, when the lane's `relevance` is not `OFF`), in `flow_stats`, whatever the lane's `relevance` setting. One unordered bulk write per batch; rows expire 15 days after their hour. They are a report for the tracking-break alarms (005/FR-085, FR-086), not data: a failed write is logged and never fails the batch, and a redelivered batch may count twice. *(Added 2026-11-30: with the relevance filter, a renamed OMS task would make its step silently never start.)*

**Archive path**
- **FR-020:** Archiving MUST NOT block or fail the journey path.
  - Batches go to a bounded queue; when it is full, or ClickHouse fails, the batch is dropped and counted.
  - ClickHouse status MUST NOT affect the app's health status.
- **FR-021:** Archive rows MUST hold:
  - the redacted payload;
  - lane, source topic, partition and offset;
  - ingest time equal to the record's Kafka timestamp.

  Noise rows are archived only when the lane's `archiveNoise` is true. Parse errors are archived without payload. A lane never runs without an adapter, so a payload is never archived unredacted.
- **FR-022:** Archive progress MUST be tracked per partition in `archive_progress`. Gaps MUST be recorded in `archive_gaps` automatically when:
  - a successful write is not contiguous with the previous one;
  - a partition's committed offset has passed its archived offset for 10 minutes (quiet partition).
- **FR-023:** A catch-up worker MUST re-archive OPEN gaps automatically while ClickHouse is healthy:
  - by direct partition reads (no consumer group);
  - claimed with leases;
  - with one deduplication token per chunk.

  Ranges below the topic's log start MUST be recorded as expired.
- **FR-024:** Writes MUST carry `insert_deduplication_token`, so a retried chunk is stored once.

**Operations**
- **FR-030:** The processor MUST publish metrics per lane:
  - records, events published, noise;
  - dead letters by stage;
  - resolution by method;
  - batch latency, consumer lag;
  - archive rows written and dropped;
  - open gaps.
- **FR-031:** Health MUST report MongoDB, Kafka and each lane's state (RUNNING, BACKING_OFF, ERROR, STOPPED). ClickHouse is reported as information only.
- **FR-032:** Every actuator endpoint other than `health` and `info` MUST require authentication. Secrets come from Vault (`secret/jeopardy/<env>/...`) and are never logged. Kafka TLS uses the shared library (001/FR-030).
- **FR-033:** The processor MUST apply the MongoDB schema on startup (002/FR-020), including the collections added here.

**Command line (platform-tools)**
- **FR-040:** `lanes` MUST provide:
  - `apply --file` (with `--dry-run`, and `--prune` to disable lanes missing from the file; lanes are never deleted);
  - `list`;
  - `report <laneId>`;
  - `acl-request --file`, which prints the MSK ACLs each lane needs.
- **FR-041:** `config publish --dir config` MUST build the bundle from the adapter, workflow, template and taxonomy YAML files. It compiles the adapter and workflow registries, and publishes only when both compile and the bundle changed.
- **FR-042:** `archive` MUST provide:
  - `status`: progress, open gaps and expiry risk per partition;
  - `backfill --topic` with offset or time range: creates MANUAL gaps for the worker.

**Local development**
- **FR-043:** Workflow trigger paths on nested JSON MUST work although the engine never receives the source payload. The processor collects every trigger path in the active bundle that is not a standard field or dimension, evaluates it per emitted event after PII redaction, and carries the value on the canonical event (`matchFields`, keyed by the path as written, values capped at 512 characters). `$.a.b` reads the whole event; `@.a` (alias `$.item.a`) reads the line item the event was fanned out for. A trigger on a redacted path carries `***REDACTED***`, never the value. The Studio dry-run uses the engine's own matcher with the same rules. *(Added 2026-11-30: found missing in v2; Flink had the payload in the same job.)*
- **FR-044:** An emit rule MAY list `excludeEventTypes`, event types it ignores. The shipped order adapter uses it so the sales order's `ORDER_COMPLETED` does not reach its 60-day trade-ins and partner promos, which close on their own processes; `ORDER_CANCELLED` still reaches them. *(Added 2026-11-30, found by the 5-item scenario.)*
- **FR-050:** The local stack MUST include:
  - the sample OMS source topics;
  - `config/lanes.local.json`;
  - synthetic samples;
  - `dev.sh processor` (runs the app), `dev.sh produce` (sends samples) and `dev.sh lanes` (applies lanes and publishes config).

  All of it is documented in the local setup guide.

### Key entities
- **Lane:** a topic's consumption settings (FR-001), with a revision.
- **Canonical event:** the compact, re-keyed event (002 model, raw payload removed).
- **Dead letter:** a parked record or event with stage, reason and position (002/FR-026).
- **Archive progress:** a partition's archived-through offset.
- **Archive gap:** an offset range to re-archive (AUTO, TRAILING or MANUAL), with status OPEN, CLAIMED, DONE or EXPIRED.
- **Lane stats:** outcome counters and unresolved samples per lane.

## Success criteria

- **SC-001:** Every synthetic sample yields exactly its golden canonical events.
- **SC-002:** A new lane and adapter published to a running processor have events flowing within 60 seconds, with no restart.
- **SC-003:** With an instance killed mid-batch, every expected event ID is on `jeopardy.journey-events.v1` at least once after restart, and IDs are identical across redelivery.
- **SC-004:** With ClickHouse stopped for part of a run, the journey path publishes every event. After ClickHouse restarts, every consumed record's position is in `raw_events`, without manual action.
- **SC-005:** A grandchild Flowable event published before its parent resolves automatically within the retry schedule.
- **SC-006:** A SHADOW lane publishes nothing and reports resolution counts that match the input.

## Assumptions
- **Adapter mappings for real topics** are written by your team in `config/adapters/*.yaml` (same format as today), checked in shadow mode, then switched LIVE.
- **Ordering:** events of one journey from different source topics are not ordered relative to each other (the sources have no key). The engine judges SLAs on event time (spec 004), as Flink did.
- **Companion orders are separate journeys,** linked by cross-order signals as in Flink. This corrects 002's plan note that companion orders share their customer order's document (research.md).
- **MSK ACLs:** each lane needs Read on its group and Read and Describe on its topic. The catch-up worker needs only topic Read. Requesting them is your team's action.
- **Raw duplicates:** a crash or rebalance between a ClickHouse write and its progress update can store a raw row twice. Readers deduplicate by source position. Exactly-once raw storage is not a goal.
- **Out of scope:** writing journeys (004), the lane screen in the console (005), re-ingest from `raw_events` (006), CF manifests and autoscaling (007).
