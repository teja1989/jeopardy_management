# Jeopardy Engine Constitution

**Version:** 1.0.0 · **Ratified:** 2026-11-29 · **Applies to:** every spec, plan, task and pull request for Jeopardy Engine v2 (ADR-016).

These principles outrank any spec, plan or task. A spec that conflicts with them must either change or amend this document first (see Governance).

## Core principles

### I. Zero silent data loss
No event is acknowledged until it is durably handled.
- A source offset is committed only after the event's raw payload is archived and its canonical event is acknowledged by MSK.
- A canonical event is acknowledged only after its MongoDB transaction commits.
- An event that cannot be handled is parked in `dead_letters` with a reason. It is never logged and dropped.
- Unresolved dead letters never expire.

### II. One writer per journey, idempotent everywhere
- Canonical events are keyed by journey key, so one journey is handled by one consumer thread.
- Every write path tolerates redelivery. Event `_id` deduplicates processing, documents carry a `version` for compare-and-set updates, and background work is claimed with leases.

### III. Deterministic engine core
- `engine-core` is pure Java: no I/O, no clock reads, no randomness. It is called as `f(workflow version, events) → state + effects`.
- Live processing and replay call the same function, so a replay result is exactly what live processing would produce.

### IV. Event-time correctness
- SLA decisions are made in event time.
- A timer fires only when its due time is behind the processing watermark, so a backlog or a replay never produces false breaches.
- Replays never re-page past breaches.

### V. Configuration first
- Source topics, partition counts, lane threads, order types, workflows, SLAs, routing rules and retention come from configuration, never from code.
- Partition counts are read from MSK, never configured.
- New topics and workflows ship without a redeploy.

### VI. Spec-driven and test-first
- Every phase has `spec.md`, `plan.md` and `tasks.md` under `specs/NNN-name/`, delivered in the same pull request as its code.
- Every functional requirement (`FR-NNN`) and success criterion (`SC-NNN`) is covered by at least one automated test that names the ID. The test catalogue in `tasks.md` maps IDs to tests.
- Tests run against real dependencies: MongoDB 6.0 replica set, Kafka, ClickHouse via containers. Mocks are only for code we don't own and can't run.
- A bug fix includes a test that fails on the old code (mutation check).

### VII. Secure by default
- Secrets come only from Vault and are never in the repo, manifests or logs.
- Kafka TLS always verifies hostnames.
- Each app has its own MongoDB user and Vault policy, with least privilege.
- PII is redacted before anything is stored.
- Inputs from configs, topics and users are validated against allow-lists. Queries never concatenate user input.

### VIII. Easy to triage
- Every log line about an event carries `journeyKey` and `eventId`.
- Every stored canonical event records what it changed (its effects).
- Every app exposes health, lag and throughput metrics per topic lane.
- Failures are visible in the console, not only in logs.

### IX. Simplicity
- Three apps (`jeopardy-event-processor`, `jeopardy-engine`, `jeopardy-console`) on Cloud Foundry, with MSK, MongoDB and ClickHouse.
- A new app, datastore or framework needs an ADR.

### X. One vocabulary
A concept has one name and one set of values from Kafka to MongoDB to API to UI: journey key, journey role, fallout status, team ID. Shared constants live in `engine-core` and are reused, never re-declared.

## Definition of done for a phase

A phase pull request is done only when:
1. `spec.md`, `plan.md` and `tasks.md` are complete, and every task is checked off or explicitly deferred with a reason.
2. Every `FR`/`SC` ID is covered by at least one passing test, listed in the test catalogue.
3. The full CI pipeline is green, including the real-dependency tests.
4. `MEMORY.md` has a handoff row: what was delivered, how it was verified, what's next.
5. Assumptions made in the spec are listed so the reviewer can overrule them.

## Governance

- Amend this constitution through a pull request that bumps its version and states why.
  - MAJOR: removes or redefines a principle.
  - MINOR: adds a principle.
  - PATCH: wording only.
- Reviewers reject a phase pull request that violates a principle without an approved amendment.
- Runtime guidance for agents is in `AGENTS.md`. Where the two disagree, this document wins.
