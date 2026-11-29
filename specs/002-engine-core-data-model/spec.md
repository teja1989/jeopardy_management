# Feature Specification: Engine core and data model (Phase 1)

**Feature:** `002-engine-core-data-model` · **Created:** 2026-11-29 · **Status:** In review
**Design:** [ADR-016](../../docs/architecture/adr-016-jeopardy-engine-v2.md) · **Constitution:** [v1.0.0](../../.specify/memory/constitution.md) · **Builds on:** [001](../001-platform-foundation/)

**Input:**
- Extract the journey logic from Flink into a pure Java library that both the live engine and replay will call.
- Give it MongoDB data access with migrations and validators.
- Remove Flink.
- Give developers one script and a guide to run everything locally.

**Decisions taken before writing (asked and answered):**
- Remove Flink in this phase. Nothing processes events end to end until spec 004; that gap is local and dev only.
- Apply MongoDB schema changes with a small built-in runner, not Mongock.
- The local setup runs the v2 stack plus the current API until spec 005.

## User scenarios and testing

### User story 1: one engine for live processing and replay (priority P1)

An engineer building the engine app (spec 004) and replay (spec 006) calls one pure function per input, with no framework underneath, and gets exactly the behaviour the Flink job had.

**Why P1:** every later phase depends on it, and replay is only trustworthy if live and replay share the code.

**Independent test:** run the 17 Flink Stage 3 scenarios and the Stage 1 adapter tests, with unchanged inputs and assertions, against the pure engine.

**Acceptance scenarios**
1. **Given** the Stage 3 scenario inputs, **when** they run through `JourneyEngine`, **then** every original assertion holds: durations, version pinning, SLA warning, jeopardy and breach, fallouts, cross-order signals, paging suppression.
2. **Given** the same inputs twice, **when** processed, **then** mutations, state and timers are byte-identical.
3. **Given** a milestone completes, **when** the result is returned, **then** its SLA timers are gone from the entity's timer table, and the result lists them as deleted.

### User story 2: journey state that survives restarts and redelivery (priority P1)

The engine app persists each event's effect atomically. A crash, a redelivery or two writers on one journey never corrupt or duplicate state.

**Independent test:** apply event streams through the unit of work against a real MongoDB 6.0 replica set, with redelivery, concurrency and an injected crash.

**Acceptance scenarios**
1. **Given** a journey's events, **when** applied through the unit of work, **then** the stored state and emitted mutations equal the in-memory engine's.
2. **Given** an already-applied event, **when** delivered again, **then** nothing is written and the outcome says DUPLICATE.
3. **Given** a failure just before commit, **when** the transaction aborts, **then** no event, journey, timer or outbox message exists.
4. **Given** two threads applying events to the same journey, **when** both finish, **then** the journey version equals the number of events, and both entities are complete.
5. **Given** a due SLA timer claimed by a worker, **when** fired through the unit of work, **then** the breach is recorded, the timer is FIRED, an alert is in the outbox, and firing it again writes nothing.

### User story 3: schema managed by the apps (priority P2)

Apps bring their database to the expected schema on startup, safely and idempotently. Malformed documents are rejected by the database itself.

**Independent test:** apply the schema to fresh, existing, conflicting and concurrently-starting databases.

**Acceptance scenarios**
1. **Given** an empty database, **when** an app starts, **then** every collection, index and validator from `schema.json` exists, and the version is recorded.
2. **Given** the schema is already recorded, **when** an app starts, **then** it does nothing.
3. **Given** an index with the same name but different options, **when** an app starts, **then** startup fails, naming the index.
4. **Given** four instances starting at once, **when** they apply the schema, **then** all succeed.
5. **Given** a document missing required fields, **when** written to a validated collection, **then** MongoDB rejects it.

### User story 4: run everything locally with one script (priority P2)

A developer with Docker, Java 21 and Maven gets a working local stack, the current API and UI, and all tests running, by following one short guide.

**Independent test:** `doctor`, `up`, `status`, `schema verify` and `bench` on a clean machine.

**Acceptance scenarios**
1. **Given** a missing or old prerequisite, **when** `doctor` runs, **then** it names it and how to fix it, and exits non-zero.
2. **Given** a clean checkout, **when** `up` runs, **then** Kafka, MongoDB (replica set, schema applied), ClickHouse and Postgres are healthy, and every topic exists.
3. **Given** `reset`, **when** run without confirmation, **then** nothing is deleted.

### Edge cases
- **An entity pinned to a workflow version no longer in the registry** fails loudly. The engine app dead-letters it in spec 004; it never silently switches versions.
- **An event without an `eventId`** can't be deduplicated, so it is rejected before any write.
- **A timer claim whose lease expired** is taken over by another worker. The old owner's late "fired" write is refused.
- **Re-parking the same dead letter** keeps one entry and its first creation time.
- **`JAVA_TOOL_OPTIONS` set** (common on corporate machines): the Java version check still works.
- **A Docker host that forbids raising the open-file limit:** ClickHouse's limit is configurable.

## Requirements

### Functional requirements

**engine-core**
- **FR-001:** `engine-core` MUST NOT depend on Flink, Spring, Kafka, MongoDB, JDBC or HTTP libraries.
- **FR-002:** The engine's processing path (`JourneyEngine`, `CompiledBlueprintRegistry`, `EntityState`, ETA scoring) MUST NOT read a clock or do I/O. Wall-clock time is a parameter, used only for the stale-alert paging rule.
- **FR-003:** The same inputs MUST produce identical mutations, state and timers.
- **FR-004:** `EventAdapter` MUST keep the Stage 1 behaviour: noise filter, 1-to-N mapping, redaction, parse errors as results, and an invalid bundle rejected while the previous one stays active.
- **FR-005:** `JourneyEngine` MUST keep the Stage 3 behaviour. It returns mutations and cross-order signals instead of emitting them to a framework, and stamps the journey role on every mutation.
- **FR-006:** SLA timers MUST be data: the entity's timer table plus, per input, the deadlines registered and deleted. A completed milestone leaves no timers behind.
- **FR-007:** A config reload MUST keep in-flight entities on their pinned workflow version.
- **FR-008:** Paging suppression MUST depend only on the supplied wall-clock time and the threshold.

**engine-store**
- **FR-020:** The schema runner MUST apply `db/mongo/schema.json` (collections, indexes, validators):
  - idempotently;
  - safely when instances start concurrently;
  - stopping on a conflicting index, with the index named;
  - recording version and checksum in `schema_migrations`, and skipping when unchanged.
- **FR-021:** Validators MUST reject malformed documents in `journeys`, `journey_events`, `fallouts`, `sla_timers`, `outbox` and `dead_letters`. A changed validator is re-applied in place. The mongosh script applies and verifies the same validators.
- **FR-022:** A journey is one document holding every entity's state and timers.
  - Saves MUST be version compare-and-set.
  - The pinned workflow MUST be stored as a reference (ID and version) and re-attached exactly on load. A missing version fails loudly, with no fallback.
  - State MUST round-trip losslessly.
- **FR-023:** The event log MUST deduplicate by event ID, store each event's effects, and return a journey's events in event-time order.
- **FR-024:** Timers MUST mirror the entity's timer table, and be claimed with leases behind a watermark. Each timer is claimed by exactly one worker; expired claims are taken over; only the current owner can mark one fired.
- **FR-025:** Outbox messages MUST be written in the state transaction, claimed with leases by exactly one relay, and marked sent only by their owner.
- **FR-026:** Dead letters MUST be keyed by source position.
  - Retries come due on schedule; expired retries become PARKED.
  - Only resolved letters carry `resolvedAt`, the only field with a TTL.
- **FR-027:** The process registry MUST record process to journey key and list children of a parent, never erasing a known journey key.
- **FR-028:** Config publications MUST be kept, and folded into a registry that knows every workflow version ever published.
- **FR-029:** The unit of work MUST apply one input atomically:
  - event append (or duplicate);
  - journey save;
  - timer sync;
  - outbox messages.

  It retries version conflicts from a fresh read.

**Removal and local development**
- **FR-040:** The Flink module, its compose services, CI job, build module, Flink agent skill and v1 e2e script MUST be removed. No main source or build file may reference Flink.
- **FR-041:** The local stack MUST:
  - run MongoDB 6.0 as a replica set;
  - apply the shared schema with the DBA script;
  - create Jeopardy topics that mirror the MSK definitions (names, partitions, keying, retention).

  It MUST be documented in `docs/development/local-setup.md` and the README.
- **FR-042:** `scripts/dev.sh` MUST provide `doctor`, `up`, `status`, `schema`, `topics`, `build`, `test`, `bench`, `api`, `ui`, `logs`, `down` and `reset`, with clear failures. `reset` requires confirmation, and the script is shellcheck-clean.

### Key entities
- **JourneySnapshot:** one entity's state and timer table.
- **EngineResult:** mutations, signals, timers registered and deleted, and whether state changed.
- **JourneyDocument:** journey key, version, and entities by key.
- **Outcome:** APPLIED or DUPLICATE, with the result and the new journey version.

## Success criteria

- **SC-001:** All 17 Stage 3 scenarios and all Stage 1 adapter tests pass on `engine-core` with unchanged inputs and assertions.
- **SC-002:** Processing a full lifecycle through the unit of work yields byte-identical mutations and final state to the in-memory engine.
- **SC-003:** 50 journeys with every event delivered twice and interleaved: the stored state equals a clean single pass for every journey, the event log holds each event once, and every duplicate is reported.
- **SC-004:** From a clean checkout with Docker, `doctor`, `up` and `status` are green within 5 minutes, and `schema verify` and a short benchmark pass.

## Assumptions
- **Journey key:** the event processor (spec 003) decides each event's journey key. This phase takes it as a parameter.
- **Outbox granularity:** one message per mutation and per cross-order signal. The relay (spec 004) fans these out to notifications and ClickHouse.
- **Fallouts:** the `fallouts` collection (work queue) is written by spec 004 from mutations. This phase defines its validator only.
- **Flink logic not ported here:** the Stage 2 correlator and out-of-order buffer, the ClickHouse sink and the Kafka payload formats. They are ported in specs 003 and 004 from git history (last version at `75c52f1`).
- **The current API and UI** keep using Postgres until spec 005. Nothing feeds them new journeys until spec 004.
