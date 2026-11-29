# Jeopardy Management & Predictive SLA Tracker — Agent Operating Rules

> **Jeopardy Engine v2 (ADR-016) is the current architecture.** Before any work, read the [constitution](./.specify/memory/constitution.md), the [spec roadmap](./specs/README.md) and the active spec under `specs/NNN-*/`. Work is spec-driven (GitHub spec-kit layout): one pull request per phase, holding `spec.md`, `plan.md`, `tasks.md`, the code and its tests. Where the v1 rules below mention Flink, PostgreSQL, Valkey, the internal Kafka cluster or Kubernetes, they are superseded by ADR-016 and the constitution, and are kept only while that v1 code still exists (PostgreSQL until spec 005; Flink was removed in spec 002).


These rules apply to **every** primary agent and sub-agent working in `/Users/tejatatini/Documents/git/jeopardy_management`.

## 1. Mandatory Session Start & End Protocol

1. **Before Planning or Writing Code:**
   - Read [`MEMORY.md`](./MEMORY.md) to check the current phase, locked ADRs, completed work, and known environment quirks.
   - Read [`docs/plan/EXECUTION_PLAN.md`](./docs/plan/EXECUTION_PLAN.md) to verify your track's owned file paths and verification gates.
   - Activate the matching specialized skill under `.agents/skills/`:
     - Architecture & reviews → `jeopardy-architect`
     - Docker Compose, DB DDLs, Configs, Simulator, K8s/CF deploy → `jeopardy-infra-data`
     - Jeopardy engine v2 (engine-core, engine-store, event processor, engine apps) → `jeopardy-engine`
     - Spring Boot 3 API, SSE, React UI, Python ML/ONNX → `jeopardy-api-ui`
     - UI/UX redesign, Google Material 3 Expressive tokens, layout & accessibility → `google-ux-design`
2. **Before Finishing Any Phase or Major Milestone:**
   - Run the phase's verification gate (build/tests/schema checks) and confirm zero regressions.
   - Update [`MEMORY.md`](./MEMORY.md) with completed deliverables, new ADRs/deviations, verification results, and exact next-step handoff notes.

## 2. Non-Negotiable Engineering Guardrails

1. **100% Open-Source Only:** Every new component MUST be pure open source (Apache Kafka KRaft, Apache Flink 1.20 OSS, PostgreSQL 16 OSS, ClickHouse OSS, Valkey 8 OSS, Spring Boot 3, React, Python XGBoost/LightGBM/ONNX, Apache Superset/Grafana OSS). Never introduce proprietary SaaS dependencies (no ClickHouse Cloud, no Aurora-only SQL extensions, no Managed Flink lock-in).
2. **Local-First Kafka Simulation:** Local development runs **Apache Kafka KRaft** in Docker Compose (no AWS MSK required). Simulators MUST publish with default/round-robin (unpartitioned) keys to faithfully test out-of-order handling.
3. **Configuration-First (Zero Hardcoding):** Never hardcode order types (60+), item types, donor carriers, or domain JSON paths in Java code. Everything flows through the 3-block Admin Config model (1-to-N Event Adapters → Reusable Milestone Templates → Order-Type Blueprints with custom `displayName` & SLA overrides) hot-reloaded via `jeopardy.config.updates`.
4. **Protect OLTP & ClickHouse:**
   - Never write all 1,000 raw Flowable/domain events per order to PostgreSQL. Drop ~95% noise in Flink Stage 1; batch-write signal upserts to monthly partitioned PostgreSQL (`200ms` / `200 rows`, key-sorted, monotonic `last_event_time` guard).
   - Never single-row insert into ClickHouse; always batch-flush (`5–10s` / `10k–20k rows`).
   - Query **PostgreSQL partial indexes** for exact *live current open* Jeopardy/Fallout counts; query **ClickHouse Materialized Views** for historical trends, percentiles, error spikes & MTTR.
5. **Non-Blocking Flink & Safe Correlation:**
   - Flowable events carry `(processInstanceId, parentProcessInstanceId)` (NO `rootProcessInstanceId`). Resolve via Flink `AsyncDataStream` + Caffeine LRU + Single-Flight coalescing against `bpmn_process_registry` (+ 15s OOO buffer & `jeopardy.dlq.uncorrelated`). Never run blocking JDBC inside Flink operators.
   - Route malformed JSON to `jeopardy.dlq.parse-errors` and apply `redactPaths` PII scrubbing before writing `raw_events` to ClickHouse.
6. **Three-Tier Safe ML & Zero-Refresh UX:**
   - Never let ML overwrite Tier-1 Hard Min/Max guardrails. Serve `.onnx` in-process inside Java Flink with instant fallback to Tier-2 learned/static baselines.
   - Stream live UI deltas from `jeopardy.ui.updates` via Spring Boot HTTP/2 **SSE (`text/event-stream`, 25s heartbeat)** for Cloud Foundry GoRouter compatibility.
7. **Sub-Agent File Ownership Discipline:** When running parallel sub-agents, strictly edit only the directories assigned to your track in `EXECUTION_PLAN.md` so parallel branches merge cleanly without conflicts.

## 3. Production-Grade Systems-Thinking Checklist (Mandatory Before Claiming Done)

Codified from PR #1 ([`docs/architecture/companion_journey_model.md`](./docs/architecture/companion_journey_model.md), ADR-012, ADR-013) so every agent designs for **failure modes, replay, and end-to-end semantic correctness** — not just happy-path features:

1. **Zero Silent Data Loss in Sinks:** Any buffered Flink sink MUST implement `CheckpointedFunction.snapshotState()` (`CheckpointedBatchFlusher`), flush synchronously on checkpoint, rethrow persistent write failures to trigger Flink replay, and isolate bad rows by bisection (`BAD_DATA` vs `RETRYABLE` vs `FATAL`). Never log-and-drop a failed batch.
2. **Event-Time Correctness & Replay Safety:** SLA timers, pause budgets, and watchdogs MUST run on **event time** (watermarks), never wall-clock processing time. Every side/broadcast input in a two-input Flink operator MUST emit `Long.MAX_VALUE` watermarks (`NonBlockingWatermarks`) so it never pins event time. Always handle out-of-order `COMPLETE`-before-`START` (backfill `startedAt` + re-anchor deadlines) and suppress paging for stale/replayed breaches (`shouldPage()`).
3. **Fail-Fast Production Runtime Guarantees:** Never silently fall back from RocksDB to heap state, and never hardcode local paths (e.g. `file:///tmp`) that override cluster/K8s checkpoint storage.
4. **Single Canonical Vocabulary Across Boundaries:** Never let Producer/Adapter, Sink, API, and UI invent slightly different string constants for the same concept (e.g. `entity_relationships.relation_type` → `JourneyRelations`, customer vs companion → `JourneyRoles`). Trace every value end-to-end from Kafka → Flink → DB column → SQL query → JSON response → UI render.
5. **Measure Business Reality, Not Raw Row Counts:** Always separate customer-facing order volume (`journey_role = 'CUSTOMER'`) from internal/companion workload (`COMPANION`) in executive KPIs, and roll up companion blocking/pausing impact onto the customer journey (`GET /api/v1/journeys/{entityKey}`).
6. **Lossless Config Round-Tripping:** Admin UI editors MUST preserve unknown/advanced JSON/YAML keys and percentage-based SLA fields when loading and re-saving blueprints; back every serializer with Vitest round-trip unit tests.
7. **Versioned Schema Migrations & Mutation-Checked Tests:** Every PostgreSQL schema change MUST be a versioned Flyway migration under `services/jeopardy-api/src/main/resources/db/migration/V*__*.sql` (never edit `V1__baseline.sql` for existing DBs), and ClickHouse rollups MUST be guarded/idempotent via `jeopardy.schema_migrations`. Verify critical bug-fix tests against real failure scenarios (MiniCluster outage/poison-row, real PG integration tests, and mutation checks proving the test fails on the old code).
