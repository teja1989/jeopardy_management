# Jeopardy Management — Rules for anyone changing this repository

These rules apply to every contributor, human or agent, primary or sub-agent. The architecture is **Jeopardy Engine
v2** ([ADR-016](./docs/architecture/adr-016-jeopardy-engine-v2.md)); how it works end to end is in
[docs/architecture/how-it-works.md](./docs/architecture/how-it-works.md). The [constitution](./.specify/memory/constitution.md)
outranks everything below: where they differ, the constitution wins.

## 1. Before and after a piece of work

1. **Before planning or writing code**
   - Read [`MEMORY.md`](./MEMORY.md): the current phase, decisions already taken, completed work, known quirks.
   - Read the [spec roadmap](./specs/README.md) and the active spec under `specs/NNN-*/` (`spec.md`, `plan.md`,
     `tasks.md`). Work is spec-driven: a behaviour change starts with its requirement (`FR-NNN`) in the spec.
   - Use the matching skill under `.agents/skills/`:
     - architecture and reviews → `jeopardy-architect`
     - MongoDB schema, ClickHouse DDL, configs, local stack, Cloud Foundry deploy → `jeopardy-infra-data`
     - engine-core, engine-store, event processor, engine app → `jeopardy-engine`
     - console API, SSE, React UI, ML/ONNX → `jeopardy-api-ui`
     - UI/UX, Material 3 tokens, layout and accessibility → `google-ux-design`
2. **Before calling a phase or milestone done**
   - Every `FR`/`SC` it touches is covered by a test that names the ID, listed in the spec's `tasks.md`;
     `python3 scripts/check-spec-trace.py` passes.
   - The affected suites pass (`./scripts/dev.sh test all` runs every suite against real MongoDB, Kafka, ClickHouse).
   - `MEMORY.md` has a handoff row: what was delivered, how it was verified, what is next.
   - Docs that describe the changed behaviour are updated in the same pull request (README, how-it-works, data-stores,
     runbook as relevant). A new or changed app, store, topic, external system or main component goes into the C4
     model `docs/architecture/c4/workspace.dsl`, re-rendered with `render.sh`.

## 2. Engineering guardrails (v2)

1. **Three apps, three stores.** `jeopardy-event-processor`, `jeopardy-engine`, `jeopardy-console` on Cloud Foundry,
   with MSK, MongoDB 6.0 and ClickHouse, secrets in Vault. A new app, datastore or framework needs an ADR. Open source
   or the platform's existing services only.
2. **Configuration first.** Never hard-code order types, item types, topics, JSON paths, SLAs, teams or routing in code.
   They come from Workflow Studio / Admin (MongoDB, published as versioned bundles in `config_publications`) or from
   `config/` seed YAML. New topics are new `topic_lanes` documents, not deploys.
3. **The journey path.** One canonical event, keyed by journey, is applied in **one MongoDB transaction** by
   `JourneyUnitOfWork`: dedupe on event `_id`, version-checked journey save, timers, fallouts, cases, `entity_views`,
   outbox. Anything else that must change with the journey goes in that transaction as a side effect, never after it.
4. **ClickHouse stays off the path.** It is written from the outbox (`AnalyticsWriter`) and the raw archive, in batches
   with deduplication tokens; it is never read to decide a milestone, an SLA or an alert. Live screens read MongoDB.
5. **Event time only.** SLA timers, pauses and watchdogs run in event time and fire only behind the watermark. Handle
   out-of-order events (complete before start). Replays never re-page past breaches.
6. **engine-core is pure.** No I/O, no clock reads, no randomness. Live processing and replay call the same code.
7. **Background work uses leases.** Timers, outbox, retries, replays, anomaly scans: claimed with a lease in MongoDB so
   any number of instances can run.
8. **Fail safe, never silently.** An event that can't be handled is parked in `dead_letters` with a reason and retried;
   offsets are committed only after the work is durable. Never log-and-drop.
9. **Secure by default.** Secrets only from Vault or the environment. Every console endpoint states its role
   (`READ`/`WRITE`/`ADMIN`). Validate inputs against allow-lists; build MongoDB filters from typed values, never from
   query text. Redact PII before anything is stored.
10. **Schema changes are versioned.** MongoDB collections, indexes and validators change only in
    `db/mongo/schema.json` with its `version` bumped (applied idempotently at startup); ClickHouse changes stay
    idempotent in `db/clickhouse/`. A field added to existing documents ships with a backfill
    (`platform-tools views rebuild` is the pattern) and a runbook step.

## 3. Before claiming done: systems checklist

1. **One vocabulary.** A concept has one name and one set of values from Kafka to MongoDB to API to UI (journey role,
   fallout status, health). Shared constants live in `engine-core`; the UI maps them in one place
   (`apps/jeopardy-ui/src/utils/health.ts` for states).
2. **What users see is decided once.** An order's state (`health`, `orderHealth`) is computed by the engine and stored;
   the console and UI read it, with one fallback rule for records stored before it existed. Tiles and the list they
   open must count the same thing.
3. **Measure business reality.** Count customer orders, with items as detail; keep companion workload separate
   (`journeyRole`).
4. **Failure modes.** For every change, say what happens on redelivery, on a crash mid-way, when MongoDB or ClickHouse
   is down, and on replay. Test the ones that matter.
5. **Tests against real dependencies.** MongoDB, Kafka and ClickHouse via Testcontainers; mocks only for code we don't
   own and can't run. A bug fix includes a test that fails on the old code (mutation check).
6. **Lossless config round-trips.** Editors keep unknown keys and percentage SLAs when loading and saving; serializers
   have round-trip tests.
7. **Check it running.** For anything a user sees, run the stack (`./scripts/dev.sh`), look at the screen, and compare
   it with what the API and the Overview say.

Documents marked "Superseded by ADR-016" (v1: Flink, PostgreSQL, Valkey, Kubernetes) are history; do not follow them.
