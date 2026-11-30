# Feature Specification: Journey engine (Phase 3)

**Feature:** `004-journey-engine` · **Created:** 2026-11-30 · **Status:** In review
**Design:** [ADR-016](../../docs/architecture/adr-016-jeopardy-engine-v2.md) · **Constitution:** [v1.0.0](../../.specify/memory/constitution.md) · **Builds on:** [001](../001-platform-foundation/), [002](../002-engine-core-data-model/), [003](../003-event-processor/)

**Input:** Build `jeopardy-engine`.
- Consume `jeopardy.journey-events.v1` and apply each canonical event to its journey in one MongoDB transaction (002's unit of work).
- Fire SLA timers only behind an event-time watermark, so a backlog never produces false breaches.
- Write routed fallouts and jeopardy cases.
- Relay the outbox: live updates and alerts to `jeopardy.notifications.v1`, and cross-order signals back to the journey topic.
- Park events that can't be processed, retry them, and never block a partition.

**Decisions taken before writing (asked and answered):**
- **Analytics:** the engine keeps writing analytics rows (milestone telemetry and fallout changes) to the outbox as `ANALYTICS` messages. The ClickHouse writer that drains them is moved to spec 007. Spec 004 has no ClickHouse code or tests.
- **Fallout routing:** read `routing_rules` and `teams` from MongoDB. Both stay empty until the console fills them (005). Until then the team is the adapter's `assignedQueue`, else a configurable default team. No Postgres in the engine.
- **Watermark:** 2 minutes allowed lateness. A partition that is caught up and quiet for 5 minutes stops holding the watermark back. Both are configurable.
- **Notification format:** Flink's UI-update and alert JSON (`KafkaJsonSerializationSchemas` at `75c52f1`) is ported field for field onto `jeopardy.notifications.v1`, so the console only changes the topic it reads.
- **Specs run one after another:** 005 starts after this PR is merged.

## User scenarios and testing

### User story 1: every canonical event updates its journey exactly once (priority P1)

**Why P1:** this is the engine.

**Independent test:** run the synthetic samples through the processor and the engine on real Kafka and MongoDB.

**Acceptance scenarios**
1. **Given** the synthetic samples, **when** processed by the processor and then the engine, **then** each journey document holds its entities, every event is in `journey_events` once, and the offsets are committed.
2. **Given** a redelivered event (same event ID), **when** applied, **then** nothing is written a second time.
3. **Given** two engine instances, **when** partitions are rebalanced mid-stream, **then** no event is lost and none is applied twice.
4. **Given** an event the engine can't apply (for example, its entity is pinned to a workflow version not in any publication), **when** processed, **then** it is parked as a PROCESSING dead letter, the partition keeps moving, and the letter is retried automatically.
5. **Given** MongoDB is unavailable, **when** events arrive, **then** nothing is committed; the batch is retried with back-off and nothing is parked or skipped.

### User story 2: SLA breaches are judged on event time, never on how late we are (priority P1)

**Why P1:** this is the roadmap's exit check. After an outage or deploy, the engine replays a backlog. Firing timers by wall clock would breach every in-flight order whose completion is still in the backlog.

**Independent test:** produce a 3-hour span of events with the engine stopped, then start it.

**Acceptance scenarios**
1. **Given** a backlog where a milestone completed before its breach time, **when** the engine catches up, **then** no breach is recorded for it.
2. **Given** a backlog where a milestone really breached, **when** the engine catches up, **then** the breach is recorded, but not paged (it is older than the stale-alert threshold of 30 minutes).
3. **Given** live traffic, **when** a deadline passes, **then** its timer fires within the allowed lateness (2 minutes) plus one scheduler interval.
4. **Given** a quiet system (no events for 5 minutes on any partition, all caught up), **when** a deadline passes, **then** the timer still fires; the watermark follows the wall clock minus lateness.
5. **Given** one partition stuck behind (lag), **when** other partitions are current, **then** the watermark is held at the stuck partition's event time.

### User story 3: fallouts land with the right team (priority P1)

**Independent test:** process a Flowable fallout event with and without a routing rule.

**Acceptance scenarios**
1. **Given** a routing rule for the fallout's template and error code, **when** the fallout opens, **then** `fallouts.team` is that rule's team.
2. **Given** no matching rule, **when** the fallout opens, **then** the team is the adapter's `assignedQueue`, else the default team.
3. **Given** the console moved a fallout to another team, **when** later events update that fallout, **then** the team is not changed back.
4. **Given** the fallout is resolved in Flowable, **when** the event is processed, **then** the fallout's status is RESOLVED with `resolvedAt`.

### User story 4: live updates, alerts and companion orders (priority P1)

**Independent test:** apply a trade-in companion event that pauses its customer order's SLA.

**Acceptance scenarios**
1. **Given** any journey change, **when** committed, **then** a UI update in Flink's format is on `jeopardy.notifications.v1` within seconds, keyed by entity key.
2. **Given** a jeopardy or breach that should page, **when** committed, **then** an alert in Flink's format is on the same topic. A suppressed (stale) alert is recorded in `jeopardy_cases` but not sent.
3. **Given** a companion order that emits a cross-order signal (pause, resume or cancel), **when** committed, **then** the signal is republished to `jeopardy.journey-events.v1` keyed by the target's journey, and applied to the target entity.
4. **Given** the relay crashes after sending but before marking sent, **when** it restarts, **then** the message is sent again (at least once). A repeated cross-order signal has the same event ID and is discarded by the engine.

### Edge cases
- **Events of one journey from different source topics** are not ordered relative to each other. The engine is order-tolerant (002), and SLAs use event time.
- **An event dated in the future** (producer clock skew) can't move the watermark past wall clock minus lateness.
- **A partition no instance consumes** holds the watermark (safe: nothing fires early). Health and the watermark lag metric show it.
- **A timer whose journey keeps failing** stays claimed until its lease expires and is retried; it never blocks other timers.
- **Analytics rows** stay `PENDING` in the outbox until the spec 007 writer drains them. They have no TTL while pending; the outbox gauge shows their count.

## Requirements

### Functional requirements

**Consuming**
- **FR-001:** The engine MUST consume `jeopardy.journey-events.v1` with one consumer group (default `jeopardy-engine`), `consumers` threads per instance (default 4), auto-commit off, `read_committed`.
- **FR-002:** Each record MUST be decoded with `CanonicalEventCodec.fromJson` and applied with `JourneyUnitOfWork.applyEvent` using the record key as journey key: one transaction per event; a duplicate event ID writes nothing (002/FR-029).
- **FR-003:** Offsets MUST be committed only after every record of the batch is applied or parked. On an infrastructure failure (MongoDB unreachable, timeouts, transient transaction errors) the batch MUST NOT be committed: rewind, back off from 1 s to 30 s, retry the same records.
- **FR-004:** Any other failure on one record (decode error, unknown workflow version, engine exception, a journey still conflicting after 5 attempts) MUST park the record as a PROCESSING dead letter with its canonical event, then continue with the next record.
- **FR-005:** PROCESSING letters MUST be retried automatically by a leased worker (2 s, 5 s, 15 s, 30 s, then up to 10 minutes) for `processingRetry` (default 24 h), then PARKED. A successful retry marks the letter RESOLVED.
- **FR-006:** The engine MUST use the config publications in MongoDB: all published versions are loaded at start (pinned entities keep their version), and a new publication is picked up within `bundleRefresh` (default 30 s).

**Watermark and timers**
- **FR-010:** After each batch and at least every `heartbeat` (default 5 s), each consumer MUST record per partition in `watermarks`: highest event time seen, last record time, whether it is caught up (lag 0), owner and update time.
- **FR-011:** The global watermark MUST be computed as:
  - partitions caught up and without records for `idleTimeout` (default 5 min) are excluded;
  - otherwise the minimum of the partitions' highest event time, minus `allowedLateness` (default 2 min);
  - when every partition is excluded: wall clock minus `allowedLateness`;
  - never more than wall clock minus `allowedLateness`;
  - a partition with no record yet holds the watermark;
  - never moves backwards (stored in `watermarks` as the topic's global document).
- **FR-012:** The scheduler MUST claim due timers (`sla_timers` due at or before the global watermark) with leases (002/FR-024) and fire each through `JourneyUnitOfWork.applyTimer`. A failed timer is left for its lease to expire.
- **FR-013:** Paging MUST be suppressed for alerts whose deadline is older than `staleAlertThreshold` (default 30 min) when fired (engine behaviour from 002, kept).

**Fallouts and cases**
- **FR-020:** Every mutation with a fallout update MUST upsert `fallouts` in the same transaction as the journey:
  - `_id` = `<journeyKey>|<entityKey>|<falloutId>`;
  - `status`: OPEN for active engine states (OPEN, RETRYING, IN_QUEUE), else RESOLVED or CANCELLED; the engine's own status in `engineStatus`;
  - template, error code, failed activity, process instance, entity, opened/resolved times, occurrence and reopen counts, source.
- **FR-021:** The team MUST be set when the fallout is first stored, in this order:
  1. an active team from a `routing_rules` match on template and error code;
  2. a rule for the template with error code `*`;
  3. the mutation's `assignedQueue`;
  4. `defaultTeam` (default `UNASSIGNED`).

  `routedBy` records which one. Rules and teams are cached and re-read every `routingRefresh` (default 30 s).
- **FR-022:** The engine MUST NOT change `team` (or any console-owned field: assignee, notes) after insert. The console MUST NOT change engine-owned fields (status, times, counts). This is the contract for spec 005.
- **FR-023:** Every alerting mutation MUST upsert `jeopardy_cases` (`_id` = case ID) in the same transaction: journey, entity, milestone, severity (only escalates), reason, message, `paged` (false when suppressed), opened time. A case MUST be closed (`status` CLOSED, `closedAt`) when its milestone completes or is cancelled, or the entity closes.

**Outbox relay**
- **FR-030:** Each transaction MUST also add an `ANALYTICS` outbox message for every mutation that emits telemetry or carries a fallout update, unless `analytics.enabled` is false.
- **FR-031:** A relay MUST claim `MUTATION` and `CROSS_ORDER_SIGNAL` messages only (never `ANALYTICS`), with leases, oldest first, and mark them SENT only after Kafka acknowledged every send of the claim.
- **FR-032:** For each `MUTATION`, the relay MUST send the UI update JSON, and also the alert JSON when the mutation should page, to `jeopardy.notifications.v1`, keyed by entity key, field for field as Flink sent them to `jeopardy.ui.updates` and `jeopardy.alerts.out`.
- **FR-033:** For each `CROSS_ORDER_SIGNAL`, the relay MUST publish a canonical event to `jeopardy.journey-events.v1` keyed by the target's journey key, converted as Flink's `CrossOrderSignalDeserializationSchema` did, with event ID `xo:<outbox id>`.

**Operations**
- **FR-040:** Metrics: events applied, duplicates, dead letters, batch latency, consumer lag, global watermark lag (wall clock minus watermark), timers fired, outbox pending by type, relay sends.
- **FR-041:** Health MUST report MongoDB, Kafka, consumers and watermark lag. Watermark lag is information only: a backlog must not get the app restarted.
- **FR-042:** Actuator endpoints other than `health` and `info` MUST require authentication; secrets come from Vault (`secret/jeopardy/<env>/{kafka,engine}`) and are never logged; Kafka TLS uses the shared library (001/FR-030).
- **FR-043:** The engine MUST apply the MongoDB schema on startup (002/FR-020).
- **FR-044:** The engine MUST resolve a nested trigger path from the event's `matchFields` (003/FR-043). A publish (Studio or `config publish`) MUST be refused when a trigger path is not a valid JSONPath, so a trigger can never silently never match. *(Added 2026-11-30.)*
- **FR-045:** A closing step MUST NOT close its entity, or cancel its SLA timers, while any step it depends on (directly or not) is still open. The close request is kept and applied when the last of those steps completes, timed at the later of the first close request and that completion. A completion event that arrives after a later one, with an earlier event time, moves the completion back (never before the start or, for a closing step, its dependencies). So topics that lag each other (billing or Flowable behind the rest) still close the entity at the right time. *(Added 2026-11-30: the sales order's completion closed 60-day trade-ins at hour 30 and disarmed their return SLAs.)*
- **FR-046:** A milestone's SLA outcome MUST be kept once decided: it is **breached** when its hard-max deadline passes before it completes, judged in event time. The breach is recorded by the breach timer or, when the completion arrives first (the timer is behind the watermark), by the completion itself if its event time is after the deadline. Completing a breached milestone keeps its status COMPLETED and its breach (`breached`, `breachedAt` = the deadline, `lateByMs`), so "breached, still open" and "breached, completed late" are always distinguishable. A breach recorded by a late completion opens a case that is closed at once (reason `COMPLETED_AFTER_BREACH`, for audit) and pages nobody. The result MUST be the same whatever order the topics deliver in, and a breach stays when a fallout on the milestone is resolved or the post-fallout watchdog fires. *(Added 2026-11-30.)*
- **FR-047:** Analytics rows MUST describe the milestone they are about: `is_breached` comes from that milestone's own outcome (never another milestone of the same order), each row carries `breach_outcome` (`NONE`, `OPEN`, `COMPLETED_LATE`) and `late_by_ms`, and a milestone's completion is written once, including a closing step whose close was held or moved back (004/FR-045). *(Added 2026-11-30: the scenario's close steps were written twice, and a completed milestone read as breached when a sibling was.)*
- **FR-048:** A fallout MUST be shown on the milestone the order is waiting on, whatever task failed: on its own task's milestone only while that milestone is still open; otherwise (the task completed, or it is no configured milestone at all) on the step in progress, preferring the same track, then the earliest open step; on the order when nothing is open. The fallout keeps the failed task (`failedActivityId`) and records why it was placed there (`placedBy`: `TASK_MATCH`, `WAITING_SAME_TRACK`, `WAITING`, `ORDER_LEVEL`). *(Added 2026-11-30: a fallout in an unconfigured task, or a completed one, was attached to the wrong step or none.)*
- **FR-049:** Every milestone, item and order MUST have one health users see: **On track**, **At risk** (its warning or jeopardy time passed), **Breached** (its breach deadline passed while open) or **Completed** (with a late note when it completed after the deadline), plus a neutral Not started and Skipped. A fallout is not a health: a milestone in fallout keeps the health its SLA gives it, and a warning or jeopardy threshold that passes during the fallout is kept (`riskLevel`), so resolving the fallout returns the milestone to that health, not to On track. An order's or item's health is its worst open milestone, except that a running order that missed an SLA anywhere (a step or item finished after its breach deadline) stays **Breached** until it closes: On track, At risk and Breached are all *in progress*, and a missed SLA cannot be un-missed, matching SLA attainment. At risk is not sticky at order level: once the step finishes on time the order is On track again. Resolving a fallout never changes health by itself; the clock does, and a step with no progress within the recovery grace window after its fallout is resolved is At risk (`POST_FALLOUT_STALL`). The engine also stamps the whole order's health (`orderHealth`, the same rule over all its records) on every record of the order, so filters match whole orders. The engine stores `health` on every entity view and milestone; `platform-tools views rebuild` adds it (and `orderHealth`) to views written before. *(Added 2026-11-30: ten engine statuses were shown to users, and a fallout hid the SLA state. Amended the same day: an order that missed an SLA showed On track again once the late step finished, while SLA attainment counted it as missed.)*
- **FR-050:** Local development: `dev.sh engine` runs the app against the compose stack, documented in the local setup guide.
- **FR-051:** The journey path MUST stay lean per event: only the SLA timers an event added, changed or removed are written (the timer table is saved with the journey, so it is exactly what `sla_timers` holds); the order's health is computed from the journey document in memory, kept on the journey, and written to the order's other records only when it changes. Measured with the production side effects: 9.9 MongoDB commands per event before, 7.4 after; a test fails above 7.5. *(Added 2026-11-30 from the code review: per-event write amplification.)*
- **FR-052:** A config refresh MUST read only publications inserted since the last one seen plus an indexed count, not every bundle ever published. A count that does not add up (a publication removed or inserted out of order) is caught at once, an edit in place by an hourly content check; either rebuilds the engines' workflow registries. Readers of the registry outside the engine (History "why") extend a cached registry the same way. *(Added 2026-11-30 from the code review: every refresh re-read every bundle, and an edited publication went unnoticed.)*

### Key entities
- **Partition watermark:** highest event time, last record time, caught-up flag, per journey-topic partition.
- **Global watermark:** the event time up to which timers may fire.
- **Fallout:** a routed work item with engine-owned and console-owned fields.
- **Jeopardy case:** an alerted milestone (or entity), open until its milestone completes.
- **Outbox message:** `MUTATION`, `CROSS_ORDER_SIGNAL`, `ANALYTICS`.

## Success criteria
- **SC-001:** The synthetic samples, through the processor and the engine, give journeys whose entities match the processor's golden events, each event stored once.
- **SC-002:** A 3-hour backlog replayed at full speed records no breach for milestones that completed in time, and records (unpaged) the one that really breached. This is the roadmap's exit check.
- **SC-003:** A companion order's cross-order signal reaches and changes its customer order's journey.
- **SC-004:** A fallout lands with the routing rule's team when one exists, and the default otherwise.
- **SC-005:** A milestone that completes after its hard-max deadline is recorded as breached and completed late, with nobody paged, whether its completion arrives before or after the breach timer fires; one that breached and is still running stays breached and open.

## Assumptions
- **Throughput:** one transaction per event. The spec 001 benchmark on your CF and MongoDB decides the consumer count; the default of 4 threads per instance is a starting point.
- **Alert delivery is at least once.** A relay crash can resend an alert; the console's Teams delivery deduplicates by case (005, `alert_deliveries`).
- **Relay ordering:** messages are sent oldest first per relay. With several instances, two updates of one entity can arrive out of order; UI updates carry their timestamp.
- **Out of scope:** console screens and Teams delivery (005), replay and the dead-letter screen (006), the ClickHouse analytics writer and failure drills (007).
