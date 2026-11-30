# Implementation Plan: Journey engine (Phase 3)

**Spec:** [spec.md](./spec.md) · **Tasks:** [tasks.md](./tasks.md)

## Shape

```
jeopardy.journey-events.v1 ──► JourneyConsumer (N threads, group jeopardy-engine)
                                  │ per record: JourneyUnitOfWork.applyEvent  (1 Mongo transaction)
                                  │   + side effects in the same transaction:
                                  │       FalloutWriter (routed), CaseWriter, analytics outbox rows
                                  │ failure on one record → PROCESSING dead letter, keep going
                                  │ infrastructure failure → rewind, back off, retry
                                  └ after batch: commit offsets, record partition watermarks
WatermarkTracker ── reads watermarks/* ──► global watermark (monotonic, stored)
TimerScheduler ── TimerStore.claimDue(watermark) ──► JourneyUnitOfWork.applyTimer
OutboxRelay ── claim MUTATION / CROSS_ORDER_SIGNAL ──► notifications.v1 (UI JSON, alert JSON)
                                                    └► journey-events.v1 (signal as canonical event)
ProcessingRetryWorker ── DeadLetterStore.claimDue(PROCESSING) ──► applyEvent again
```

Same structure as the event processor: a Spring-free `EngineRuntime` wires everything (tests run the real thing), and a thin
Spring Boot app adds properties, Vault, security, health and metrics.

## Modules
- **engine-store** (shared):
  - `JourneyUnitOfWork`: a `SideEffect` hook called inside the transaction after the journey is saved. The 002 behaviour is unchanged when none is registered.
  - `FalloutStore`, `CaseStore`: upserts with engine-owned fields `$set` and console-owned fields `$setOnInsert`.
  - `RoutingTable`: rules and teams snapshot, matching order of FR-021.
  - `WatermarkStore`: partition documents, global computation (pure function, unit-tested) and monotonic save.
  - `OutboxStore`: `claim(types, …)`, `TYPE_ANALYTICS`, `pendingCount(type)`.
  - `StoreCodec`: `mutation`, `signal` made public for the relay.
- **engine-app** (new, `services/jeopardy-engine/engine-app`, CF app `jeopardy-engine`):
  - `EngineRuntime`, `config/EngineProperties`, `config/EngineConfiguration`, `config/SecurityConfiguration`.
  - `consume/JourneyConsumer` (one thread, own `KafkaConsumer` and own unit of work), `consume/Failures` (infrastructure versus record failure).
  - `consume/EngineBundles`: one `JourneyEngine` per thread, all publications folded at start, new ones applied on refresh.
  - `time/WatermarkTracker`, `time/TimerScheduler`.
  - `outbox/OutboxRelay`, `outbox/NotificationJson` (Flink format), `outbox/SignalEvents`.
  - `retry/ProcessingRetryWorker`.
  - `ops/EngineMetrics`, `ops/EngineHealthIndicator`.

## Key decisions
- **Side effects inside the transaction, not in the relay.** Fallouts and cases are read by the console as the truth; writing them with the journey means they can never disagree with it, and routing happens once, at insert.
- **Watermark from event time, not Kafka timestamps.** Journey-topic records carry the processor's publish time, which is wall clock during a backlog. The canonical event's `eventTimeMs` is what SLAs are measured on.
- **Caught-up flag from the consumer's own lag** (`KafkaConsumer.currentLag`), so idleness only excludes partitions that really have nothing left to read. Unknown lag counts as not caught up.
- **Global watermark is computed by whichever instance runs the scheduler tick** from all partition documents, and stored monotonic. Every instance runs a scheduler; timer claims are leased, so they never double-fire.
- **Infrastructure versus record failures:** MongoDB socket, timeout, not-primary, and errors labelled `TransientTransactionError` or `RetryableWriteError` mean "retry the batch". Everything else is about the record and is parked. Parking itself failing is an infrastructure failure (no commit).
- **Cross-order signals on the journey topic,** not a separate topic: one consumer, one ordering per journey, and the event-ID dedup of 002 covers relay resends.

## Configuration (`jeopardy.engine.*`)

| Key | Default |
|---|---|
| `kafka.group-id` | `jeopardy-engine` |
| `kafka.journey-topic` | `jeopardy.journey-events.v1` |
| `kafka.notifications-topic` | `jeopardy.notifications.v1` |
| `consumers` | 4 |
| `max-poll-records` | 200 |
| `watermark.allowed-lateness` | 2m |
| `watermark.idle-timeout` | 5m |
| `watermark.heartbeat` | 5s |
| `timers.interval` / `lease` / `batch-size` | 1s / 60s / 200 |
| `stale-alert-threshold` | 30m |
| `relay.interval` / `lease` / `batch-size` | 200ms / 60s / 500 |
| `retry.interval` / `window` | 2s / 24h |
| `routing.default-team` / `refresh` | `UNASSIGNED` / 30s |
| `analytics.enabled` | true |
| `bundle-refresh` | 30s |

## Testing (lean, as agreed)
- `WatermarkStoreTest` (unit): the global rules of FR-011.
- `EngineSamplesIntegrationTest`: processor and engine on real Kafka and MongoDB, samples to journeys, notifications on the topic.
- `BacklogIntegrationTest`: SC-002, plus the cross-order signal (SC-003) and routing (SC-004), with canonical events produced directly onto the journey topic.
- Existing engine-core and engine-store suites unchanged and green.
