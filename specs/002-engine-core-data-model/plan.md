# Implementation Plan: Engine core and data model (Phase 1)

**Spec:** [spec.md](./spec.md) · **Date:** 2026-11-29

## Summary

- **engine-core:** the Flink job's journey logic moves into `services/jeopardy-engine/engine-core`, a pure Java library.
  - Adapters, workflows, entity state and the ETA scorer move as-is.
  - The 2,100-line Stage 3 operator becomes `JourneyEngine` with the same method bodies. Flink's state, timers, collector and broadcast are replaced by plain inputs and outputs.
- **engine-store:** a new `services/jeopardy-engine/engine-store` gives it MongoDB persistence: a schema runner, seven stores, and a one-transaction-per-input unit of work.
- **Flink removed;** the local stack and a developer script replace the old setup.

## Technical context

| Item | Value |
|---|---|
| Language | Java 21 |
| Libraries | Jackson 2.17, Jayway JsonPath 2.9, ONNX Runtime 1.19 (core); MongoDB driver 5.1 (store) |
| Storage | MongoDB 6.0 replica set (multi-document transactions, majority write concern, snapshot reads) |
| Testing | JUnit 5, AssertJ; Testcontainers 1.21 `mongo:6.0`; Python unittest for `dev.sh` |
| Local stack | Docker Compose: Kafka KRaft, MongoDB 6.0 replica set, ClickHouse 24.8, Postgres 16 (until spec 005) |

## Constitution check

| Principle | How this phase complies |
|---|---|
| I. Zero silent data loss | Unit of work is all-or-nothing (crash test); unresolved dead letters never get a TTL field |
| II. One writer, idempotent | Event `_id` dedupe, version compare-and-set on journeys, leased claims for timers and outbox (concurrency tests) |
| III. Deterministic core | Purity test (no framework imports, no clock, no I/O); determinism test; the ETA scorer's wall-clock fallback removed |
| IV. Event time | Timers are event-time deadlines claimed only behind a watermark; paging uses the supplied clock only |
| V. Configuration first | Workflows referenced by version from published config; schema from `schema.json` |
| VI. Spec-driven, test-first | Every FR/SC named in a test; mutation checks below |
| VII. Secure by default | No secrets in code or compose beyond local-only defaults; validators reject malformed writes |
| VIII. Easy to triage | Every stored event records its effects; dead letters are grouped by stage and reason |
| IX. Simplicity | Built-in schema runner instead of Mongock; one journey document instead of per-entity documents |
| X. One vocabulary | `engine-core` holds the shared model; store uses the same field names |

## Design decisions

1. **A textual port, not a rewrite.**
   - `JourneyEngine` keeps Stage 3's method bodies. Small stand-ins (`TimerService`, `Collector`, a state holder, `TimerTable`) take Flink's place.
   - Risk of behaviour drift is controlled by running the original 17 scenarios with an in-memory driver that reproduces MiniCluster semantics.
   - Mutation checks prove those scenarios catch SLA-logic changes.
2. **Workflow by reference.**
   - Journeys store `blueprintId` and `blueprintVersion`, not the workflow copy Flink kept in RocksDB.
   - On load, the exact version comes from a registry folded from every config publication.
   - The existing `getBlueprintVersion` falls back to the latest version when the exact one is missing. That would silently move in-flight orders, so a strict `getExactBlueprintVersion` was added and is the only one the store uses.
3. **One document per journey.** All entities of a customer order, including items and companion orders, live in one document: one version, one compare-and-set, one transaction. Re-keying by journey (spec 003) means one writer per journey anyway.
4. **Duplicates abort the transaction.** A duplicate-key insert aborts a MongoDB transaction on the server, so the unit of work leaves by throwing an internal signal and reports DUPLICATE, rather than trying to commit.
5. **Timers twice, deliberately.**
   - The journey document's timer table is the source of truth.
   - `sla_timers` mirrors it for the scheduler's indexed "what's due" query.
   - Fired timers become FIRED, with a 7-day TTL, for audit.
6. **Developer script over a Makefile.** A single bash script with `doctor` gives actionable messages on every OS with Docker. It is tested by Python unit tests plus a full stack smoke test in CI.

## Project structure

```text
services/jeopardy-engine/
  pom.xml                                   parent (Java 21, dependency management)
  engine-core/   model/, adapter/ (EventAdapter, CompiledAdapterRegistry),
                 engine/ (JourneyEngine, CompiledBlueprintRegistry, EntityState, OnnxEtaPredictor,
                 TimerService, TimerTable, Collector, JourneySnapshot, EngineResult)
  engine-store/  SchemaManager, StoreCodec, JourneyStore, EventLog, TimerStore, OutboxStore,
                 DeadLetterStore, ProcessRegistryStore, ConfigStore, JourneyUnitOfWork
db/mongo/schema.json                        + version 2, validators, schema_migrations
db/mongo/jeopardy-schema.js                 + applies and verifies validators
docker-compose.yml                          - Flink, + MongoDB replica set, mongo-init
infra/msk/topics.local.json                 local mirror of topics.json
scripts/dev.sh, scripts/tests/              developer script and its tests
docs/development/local-setup.md, README.md  developer guide
```

**Removed:**
- `services/jeopardy-flink`;
- `scripts/run-e2e-test.sh`;
- `.agents/skills/jeopardy-flink-engine`;
- the Flink CI job and compose services.

## Verification

- **Mutation checks:**

  | Change made | Caught by |
  |---|---|
  | Breach not marked BREACHED | Scenarios fail |
  | Pause time ignored in duration | Scenarios fail |
  | Timer cancellation on completion removed | The contract test fails. The scenarios did not catch this: the gap is closed by FR-006. |
  | Outbox written outside the transaction | Atomicity test fails |
  | Timer claim ignoring state | Concurrency test fails |
  | `dev.sh` Java check using the first line | `dev_sh_test` fails |

- **Real stack:** `dev.sh up` → `status` all ok in about 40–50 s here; API and UI start against it; local benchmark passes.
