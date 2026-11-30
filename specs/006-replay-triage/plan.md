# Plan: Replay and triage

**Spec:** [spec.md](./spec.md)

## Shape (batch A)

```
console                         MongoDB                          engine (ReplayWorker, leased)
POST /replay-jobs  ─────────►  replay_jobs {DRY_RUN_REQUESTED}  ─► claim → select journeys → rebuild each (JourneyReplayer)
                                replay_diffs (one per journey)   ◄─  diff vs live state; summary → DRY_RUN_READY
POST /replay-jobs/{id}/apply ► replay_jobs {APPLY_REQUESTED}    ─► claim → per journey, one transaction:
  (ADMIN)                                                           reload + rebuild (includes any new live event),
                                                                    CAS-save journey, sync timers, entity views,
                                                                    fallouts (team kept), close corrected cases,
                                                                    outbox ANALYTICS_REPLACE (no notifications)
                                                                  → APPLIED (counts, approver, audit)
AnalyticsWriter: ANALYTICS_REPLACE → DELETE the entities' ClickHouse rows, INSERT rebuilt rows,
                 recompute hourly aggregates for affected hours older than 2 h; newer hours queued and done later.
```

## Rebuild (engine-store `JourneyReplayer`)
- Input: the journey's `journey_events` (`event` field, a stored canonical event) sorted by event time then id; the latest registry; the current global watermark; wall-clock now.
- Fresh `JourneySnapshot` per entity; for each event: first fire every pending timer (any entity) due at or before the event's time, in due order; then `engine.onEvent`. After the last event, fire timers due at or before the watermark.
- `onTimer` gets wall-clock now, so every alert is "stale" (recorded, never paged), and replay writes no notification rows anyway.
- Output: rebuilt snapshots per entity, all mutations in order.

## Diff (`ReplayDiff`)
Per entity and milestone: status before/after, completion before/after, breached before/after, workflow version before/after. Breach = milestone status BREACHED or a breached entity rollup. Summary counts: breaches closed, added, journeys changed/unchanged/refused.

## Safety
- Incomplete history: refuse when the journey's `createdAt` is older than now − retention + 1 day, or an entity in the live journey has no stored events.
- Concurrency: rebuild happens inside the apply transaction; the journey version compare-and-set retries on a live write.
- Jobs resumable: per-journey progress in `replay_diffs` (`applied` flag); the job lease is renewed while running.
- Same configuration as approved: the dry-run records the publication it used (`bundleVersion`); if a newer one is
  published before the apply, the apply fails and asks for a new dry-run, so an admin never applies a diff they did not see.
- Diff noise: a deadline that differs only on a milestone completed on both sides, at the same time and with the same
  breached outcome, is not a change (an instantly completed close step has no deadline live but one in a rebuild).

## Known limitations (batch A)
- Cross-order signals are not re-sent by a replay; replay companions explicitly (they are their own journeys).
- A writer that stalls for longer than its job lease can overlap with the instance that resumes the job; each journey's
  apply is still one transaction with a version check, so the effect is a repeated, identical apply, never a lost one.
- Replay diffs are kept 30 days, jobs (the audit) one year.

## API (console)
- `POST /api/v1/replay-jobs` (signed in) `{orders:[...]} | {filter:{orderType, blueprintId, status, breachedOnly, createdFrom, createdTo}}` → dry-run job.
- `GET /api/v1/replay-jobs`, `GET /api/v1/replay-jobs/{id}`, `GET /api/v1/replay-jobs/{id}/diffs?changedOnly=`.
- `POST /api/v1/replay-jobs/{id}/apply` (ADMIN).
- `GET /api/v1/journeys/{key}/explain?entityKey=` → timeline and "why".

## Testing (lean)
- engine-store: replayer and diff on real MongoDB (SC-001 core: wrong SLA → breaches; corrected registry → replay closes exactly those).
- engine-app: worker end to end with a live event during apply (SC-002), no notifications on the topic.
- console: API roles and the explain endpoint inside `ConsoleIntegrationTest`.
- ClickHouse correction: SQL builder unit test; local stack check (ClickHouse testing kept lean by agreement).
