# Research: Journey engine (Phase 3)

## Watermark: what Flink did, and what changes
Flink used `forBoundedOutOfOrderness(30 s)` plus `withIdleness(60 s)` on Kafka record timestamps. Two things change:
- **Event time, not record timestamps.** Journey-topic records are written by the processor, so their Kafka timestamp is
  the processor's publish time: during a backlog that is wall clock, which would fire every deadline in the backlog at
  once. The canonical event's `eventTimeMs` is what deadlines are computed from (002), so the watermark uses it too.
- **Idleness needs "caught up".** Flink's idleness excludes a split that produced nothing for a while, even when it
  just can't keep up. Here a partition is idle only if its consumer's lag is 0 and nothing arrived for `idleTimeout`.
  A stuck or slow consumer holds the watermark, which is what makes the backlog safe.
- **When everything is idle** the watermark follows wall clock minus lateness, so SLAs still fire in a quiet night.
  Flink stalled there (the "watermark-age alert" note in the engine).

Defaults agreed with the owner: 2 minutes lateness (Flink's 30 s was below the old Stage 2 buffer budget and was raised in
practice), 5 minutes idle. Both configurable.

## Why fallouts and cases are written in the event's transaction
The alternative was a relay that reads `MUTATION` outbox messages and writes `fallouts`. That makes the work queue
eventually consistent with the journey and needs its own idempotency. Inside the transaction they can't disagree with the
journey, routing happens once (on insert), and a redelivered event writes nothing at all (002 dedup).

## Team ownership
The old API let users move a fallout between teams (V4 `assignment_events`). The engine therefore sets `team` only with
`$setOnInsert`; every later engine update leaves it alone. The console must not write status or times: those follow
Flowable and the domain events.

## Cross-order signals on the journey topic
Flink had a separate topic `jeopardy.cross-order.signals` and a second source. Here the relay republishes the signal as a
canonical event keyed by the target journey: one consumer, per-journey ordering, and the event ID `xo:<outbox id>` makes a
relay resend a duplicate that the unit of work discards. ADR-016 has only two Jeopardy topics; this keeps it that way.

## Notification format
Copied field for field from `KafkaJsonSerializationSchemas` at `75c52f1`. One trap found by the backlog test: a live update
about an alerting milestone carries `eventType = JEOPARDY_ALERT` (the engine's delta type), exactly like Flink. Readers must
use `opsAlert: true` to recognise a paging alert. Spec 005 must keep that rule.

## Analytics rows without a writer
Accepted risk (owner decision): `ANALYTICS` messages stay `PENDING` with no TTL until the spec 007 writer drains them. At
roughly one row per milestone change, a week of production volume is a few GB in MongoDB. The `jeopardy.engine.outbox.unsent`
gauge (tag `type=ANALYTICS`) shows the count; `ANALYTICS_OUTBOX_ENABLED=false` turns the rows off.

## Runnable jars renamed `*-exec.jar`
Spring Boot's repackage replaced the plain jar, so `event-processor` could not be a dependency of the engine's end-to-end
test. Both apps now publish the runnable jar with the `exec` classifier; `dev.sh` was updated. CF manifests arrive in 007
and will point at `*-exec.jar`.
