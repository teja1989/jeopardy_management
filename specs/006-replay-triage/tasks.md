# Tasks: Replay and triage (Phase 5)

**Spec:** [spec.md](./spec.md) · **Plan:** [plan.md](./plan.md)

**Test scope (agreed):** lean; real MongoDB and Kafka where it matters; ClickHouse via SQL-builder tests and the local stack.

## Batch A
- [x] T001 `JourneyReplayer` and `ReplayDiff` (engine-store)
- [x] T002 `ReplayJobStore` (jobs, diffs, leases, resume) and selection by orders or filter with the cap
- [x] T003 `ReplayApplier`: rebuild in the transaction, CAS save, timers, views, fallouts, cases, ANALYTICS_REPLACE
- [x] T004 Engine `ReplayWorker`; AnalyticsWriter handles ANALYTICS_REPLACE with aggregate recompute
- [x] T005 Console API: replay jobs, apply (ADMIN), explain
- [x] T006 UI: Replay screen, order timeline and "why" panel
- [x] T007 Tests, local stack check, docs

## Batch B (next PR)
- [ ] T020 Re-ingest from ClickHouse raw events (lane, window), then rebuild
- [ ] T021 Dead-letter screen (ADMIN retry/discard, groups, audit)

## Test catalogue

| ID | Test or check |
|---|---|
| FR-001 | `ReplayWorkerIntegrationTest#jobLifecycleAndResume` (filter and orders selection); `ConsoleIntegrationTest#replayJobs` (anyone signed in creates; bad filter and date refused) |
| FR-002 | `ReplayIntegrationTest` SC-001 case (rebuild on the latest version, timers in event time) |
| FR-003 | `ReplayIntegrationTest` SC-001 case (diff, live state untouched); `ReplayWorkerIntegrationTest` (summary incl. unchanged) |
| FR-004 | `ReplayIntegrationTest` SC-001 and SC-002 cases; `ConsoleIntegrationTest#replayJobs` (WRITE 403, ADMIN once, then 409) |
| FR-005 | `ReplayIntegrationTest` SC-001 case (open case closed REPLAY_CORRECTED; mutation-checked) |
| FR-006 | `ReplayIntegrationTest` SC-001 case (no MUTATION or notification outbox rows) |
| FR-007 | `AnalyticsCorrectionTest` (2 tests); local stack check in the PR |
| FR-008 | `ReplayIntegrationTest#incompleteHistoryIsRefused` |
| FR-009 | `ReplayWorkerIntegrationTest` (requester, approver, bundle version; a config published after the dry-run fails the apply) |
| FR-010 | `ReplayWorkerIntegrationTest#jobLifecycleAndResume` (lease, resume on another instance) |
| FR-011 | `ConsoleIntegrationTest#replayJobs`; `replay.test.ts` (request body, encoded ids, polling) |
| FR-016 | `ConsoleIntegrationTest#replayJobs` (READ and WRITE get 403 on create, list and diffs; ADMIN runs and applies) |
| FR-012 | `ConsoleIntegrationTest#explainWhy`; `replay.test.ts` (explain URL); `history.test.ts` (History tab in words); `health.test.ts#stepWhy` (the per-step why) |
| FR-020 | manual: future scope (deferred 2026-11-30 for the MVP launch) |
| FR-021 | manual: future scope (deferred 2026-11-30 for the MVP launch) |
| FR-022 | manual: future scope (deferred 2026-11-30 for the MVP launch) |
| SC-001 | `ReplayIntegrationTest` (wrong fraud SLA fixed: ORD-A false breach closed, ORD-B real breach kept, ORD-C open case closed) |
| SC-002 | `ReplayIntegrationTest` (live event during apply applied once and included) |
| SC-003 | manual: future scope (deferred 2026-11-30 for the MVP launch) |
