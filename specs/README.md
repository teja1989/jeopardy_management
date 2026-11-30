# Jeopardy Engine v2: specs and delivery roadmap

Jeopardy Engine v2 ([ADR-016](../docs/architecture/adr-016-jeopardy-engine-v2.md)) is built spec-first, one phase at a time, using the [GitHub spec-kit](https://github.com/github/spec-kit) layout. The rules every phase follows are in the [constitution](../.specify/memory/constitution.md).

## How a phase works

1. **Spec** (`spec.md`): user stories with acceptance scenarios, functional requirements (`FR-NNN`), measurable success criteria (`SC-NNN`), and assumptions the reviewer can overrule.
2. **Plan** (`plan.md`): technical context, constitution check, project structure, design decisions.
3. **Tasks** (`tasks.md`): ordered tasks with file paths, tests first. It ends with a **test catalogue** mapping every `FR`/`SC` to the tests that prove it.
4. **Code and tests,** in the same pull request as the spec.
5. **Gate:** CI green, test catalogue complete, `MEMORY.md` handoff row. The next phase starts after the pull request is merged.

Requirement IDs are unique within a spec. When referenced from elsewhere, use `<spec number>/<ID>`, for example `003/FR-007`.

## Roadmap

| # | Spec | Delivers | Exit check | Size | Status |
|---|------|----------|------------|------|--------|
| 0 | [001-platform-foundation](./001-platform-foundation/) | Constitution, ADR-016, MongoDB collections and indexes, MSK topic provisioning, Vault layout and policies, inline-PEM Kafka TLS, MongoDB latency benchmark, removal of the Kubernetes, Terraform and Valkey infrastructure | Benchmark run on CF shows the latency budget holds at 10× peak | 2–3 days | Merged (PR #4); SC-003 run on CF pending |
| 1 | [002-engine-core-data-model](./002-engine-core-data-model/) | `engine-core` library extracted from the Flink module (adapters, workflows, journey engine, ONNX scorer), MongoDB data access (built-in schema runner, validators, stores, atomic unit of work), Flink removed, local developer setup (`scripts/dev.sh`) | All existing engine tests pass unchanged on the library | 1 week | Merged (PR #5) |
| 2 | [003-event-processor](./003-event-processor/) | `jeopardy-event-processor`: config-driven topic lanes, journey key resolution, re-key publish, raw archive to ClickHouse, dead letters, per-lane metrics | Recorded sample yields expected canonical events; new topic needs no deploy; instance kill loses nothing | 1 week | Merged (PR #6); kill and outage drills moved to 007 |
| 3 | [004-journey-engine](./004-journey-engine/) | `jeopardy-engine`: transaction per event, dedupe, routed fallouts and cases, watermark-gated SLA timers, outbox relay (Flink-compatible notifications, cross-order signals), dead-letter retry | No false breach after a simulated backlog (tested over 3 hours) | 1.5 weeks | Merged (PR #7); ClickHouse analytics writer moved to 005 batch B |
| 4 | [005-console](./005-console/) | `jeopardy-console` in two batches. **A:** API on MongoDB (about 26 routes instead of the old API's 67), React UI bundled, Azure AD sign-in with READ/WRITE/ADMIN, groupless live updates, Teams alerts. **B:** Workflow Studio on MongoDB, ClickHouse analytics writer and dashboards, incidents, assistant, Postgres removed | Every screen works on the console; Postgres gone | 2 weeks | Merged: A (PR #8), B1 (PR #9), nested triggers (PR #10), B2 (PR #11), real-order fixes (PR #12) |
| 5 | [006-replay-triage](./006-replay-triage/) | Two batches. **A:** replay from stored events (dry-run, diff, ADMIN apply, audit, corrected dashboards), Replay screen, order timeline and "why" panel. **B:** re-ingest from ClickHouse raw events (adapter fixes, SHADOW backfill), dead-letter screen (ADMIN) | Fixing a wrong SLA rule and replaying closes exactly the false breaches, with no Teams alerts | 2 weeks | Batch A in review; B next |
| 6 | 007-production-readiness | CF manifests and autoscaling for the 3 apps, dashboards and alerts, 10× load test, failure drills (incl. 003's kill, ClickHouse outage, shadow and backfill drills; 004's MongoDB outage), runbook, two live-analytics fixes found in 006a (a milestone completed after its deadline is counted breached even when its breach timer never fired, recorded with a closed case and no Teams alert; close steps no longer written twice to ClickHouse, then a replay of affected orders), and three readiness guides (MongoDB DBAs, DevOps/platform, developers; in the repo and as shareable pages; MongoDB sizing from ADR-016 volumes) | Lag < 1 min at 10×; no lost events in any drill | 1 week | Not started |

## Defaults every spec assumes until changed

These come from the agreed design. A spec repeats the ones it depends on in its own Assumptions section.

| Item | Default |
|---|---|
| MongoDB | 6.0 replica set, database `jeopardy`, one user per app |
| Jeopardy MSK topics | `jeopardy.journey-events.v1`: 96 partitions, 7 days. `jeopardy.notifications.v1`: 12 partitions, 3 days. Both zstd, replication 3, `min.insync.replicas` 2 |
| Retention | Canonical events 90 days (MongoDB); raw payloads, journeys, fallouts 180 days |
| Replay | Anyone signed in can dry-run; only admins apply; past breaches never re-sent to Teams |
| Payload limits | Configurable per topic lane (`maxPollRecords`, `maxFetchBytes`); defaults 200 records / 16 MB |
| Autoscaling | CPU-based CF App Autoscaler; lag-based once custom metrics are confirmed |
| Platform | Cloud Foundry (Java 21, Spring Boot 3.3), Vault for secrets, ClickHouse on VMs |
