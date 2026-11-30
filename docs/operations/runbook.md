# Jeopardy runbook (spec 007)

For on-call and the platform team. What each alert means, what to do, the routine operations, and the go-live
checklist. Which store serves what: [data-stores.md](../architecture/data-stores.md). Deploying:
[deploy/cloudfoundry/README.md](../../deploy/cloudfoundry/README.md). Alert thresholds: [alerts.md](./alerts.md).

**The rule that keeps you safe:** Kafka keeps the source topics, and the journey topic for 7 days. While events sit
in Kafka nothing is lost. Almost every incident below is "something is slow or down, events wait, fix it, they
drain". Do not delete topics, consumer groups or MongoDB collections to "unstick" anything.

## How the pieces fail

| If this is down | Journeys | Teams alerts | Dashboards (Insights) | What catches up afterwards |
|---|---|---|---|---|
| Event processor | pause | pause | stale | Processor resumes from its committed offsets |
| Engine | pause | pause | stale | Engine resumes from the journey topic; SLA timers fire in event time, so no false breaches |
| MongoDB | pause | pause | stale | Both apps retry; nothing is committed until MongoDB answers |
| ClickHouse | **keep working** | **keep working** | stale | Analytics rows wait in the outbox; raw archive gaps are re-read from Kafka |
| Console | keep working | **paused** (the console sends Teams cards) | unavailable | Alerts wait on `jeopardy.notifications.v1` (3 days) and are sent once it is back |
| MSK | pause | pause | stale | Everything resumes from committed offsets |

## Alerts

### JeopardyAppDown
An app instance stops answering its metrics endpoint.
1. `cf app <app>`: crashed or starting? `cf events <app>` shows why (out of memory, failed health check, push).
2. `cf logs <app> --recent`: look for the first `ERROR` after start: usually Vault login (AppRole or `VAULT_ADDR`),
   MongoDB (URI, user, network) or MSK (truststore, ACL).
3. If a deploy caused it: `cf rollback <app>`.

### EngineBehindEventTime
The engine's watermark (the event time it has processed up to) is more than 5 minutes (warning) or 15 minutes
(critical) behind the clock. SLA timers fire on the watermark, so **alerts are late** by about this much. They are
never false: they fire in event time once the engine catches up.
1. Is the processor publishing? Grafana "Canonical events published per second". If zero, see ProcessorConsumerLag
   or LaneBatchesFailing.
2. Is the engine failing? EngineBatchesFailing, MongoCommandsSlow.
3. Is one partition idle? A topic partition with no traffic holds the watermark back until the idle timeout
   (`WATERMARK_IDLE_TIMEOUT`). Normal at night; the warning clears by itself.

### EngineConsumerLag
The engine is far behind on at least one journey-topic partition.
1. MongoDB slow? (MongoCommandsSlow, MongoPoolWaiting). The engine does one transaction per event.
2. Not enough threads? Each engine thread handles some partitions. Scale per "Scale the engine" below.
3. A poison journey? `cf logs jeopardy-engine` for repeated errors on one journey key: those events become
   PROCESSING dead letters after the retry window and the partition moves on.

### ProcessorConsumerLag
The event processor is far behind on a source topic. It reads every raw message (about 40M a day, noise included).
1. CPU high on all instances? The autoscaler adds instances up to 12; check `cf app jeopardy-event-processor`.
2. Instances cannot exceed a topic's partitions: extra instances sit idle. Ask the topic owner for partitions.
3. MongoDB slow (correlation lookups)? See MongoCommandsSlow.

### EngineBatchesFailing
Engine batches fail repeatedly: an infrastructure problem (MongoDB or MSK), not bad data (bad data becomes dead
letters and the batch goes on). The batch is retried with backoff and nothing is committed.
1. `cf logs jeopardy-engine --recent`: MongoDB write concern, transaction or network errors; Kafka errors.
2. MongoDB: primary elections, disk, connections (DBA). MSK: broker health.

### LaneBatchesFailing
A lane keeps failing a batch. Most often its adapter is missing from the published configuration (the processor
refuses to archive payloads it cannot redact) or MSK/MongoDB are unavailable.
1. `platform-tools lanes report --lane=<id>`.
2. Republish configuration if an adapter is missing: `platform-tools config publish`.
3. To stop a broken lane without stopping the others, see "Pause a lane".

### DeadLettersArriving
More than 50 dead letters in 15 minutes on one lane and stage.
- `PARSE`: the source sends something that is not JSON. Tell the source owner.
- `MAPPING`: the adapter does not understand a new event shape. Fix the adapter in Workflow Studio and publish.
- `CORRELATION`: the journey key could not be found (parent process unknown). These retry for 30 minutes on their
  own; a steady stream means the parent events never arrive (check that lane).
- `PROCESSING`: the engine could not apply an event. Look at the logs for the error.
Dead letters are kept in MongoDB `dead_letters`. Re-processing them from a screen is future scope.

### NotificationsNotDelivered
More than 1,000 live updates and Teams alerts are waiting in the engine's outbox: the relay cannot publish to
`jeopardy.notifications.v1`.
1. MSK reachable from the engine? ACL to write the notifications topic?
2. `cf logs jeopardy-engine` for relay errors. Rows are sent once MSK accepts them; none are lost.

### AnalyticsNotDelivered
Analytics rows waiting for ClickHouse: dashboards (Insights) are stale. Journeys and alerts are fine.
1. ClickHouse up? Disk? `SELECT 1` from the console host.
2. After a ClickHouse schema change, check the `ALTER`s in `db/clickhouse/init.sql` ran **before** the engine was
   deployed: rows with unknown columns are refused until they exist.

### RawArchiveGaps
Raw payloads could not be archived to ClickHouse for a while; the catch-up worker re-reads the missed offsets from
Kafka. It must finish before the source topic's retention runs out.
1. `platform-tools archive status`.
2. If ClickHouse was down for long, check the source topics' retention against the oldest gap; if it is close,
   run `platform-tools archive backfill` for that topic and window now.

### MongoCommandsSlow
MongoDB commands average more than 50 ms for one app. The engine budget is one transaction per event.
1. Involve the DBA: slow query log, primary CPU, disk latency, replication lag.
2. Missing index? The apps create their indexes on start (`db/mongo/schema.json`); the DBA can compare.
3. The CF benchmark (`platform-tools bench`) measures the latency from CF; rerun it to compare with go-live.

### MongoPoolWaiting
Threads queue for MongoDB connections. Usually a symptom of slow commands; otherwise the pool is too small for the
threads (engine instances × consumers). Do not just raise the pool: check MongoCommandsSlow first.

### JvmHeapHigh
Heap above 90% for 10 minutes. The apps exit on out-of-memory and CF restarts them, so this is a warning.
Raise the app's memory in `vars/<env>.yml` and push; report it if it grows without load (a leak).

### ConsoleErrors
More than 5% of console requests fail. `cf logs jeopardy-console`: MongoDB, ClickHouse (only Insights pages) or
Azure AD sign-in errors.

## Routine operations

### Deploy and roll back
`deploy/cloudfoundry/push.sh <env> <app> <jar>`, in order: ClickHouse `ALTER`s, event processor, engine, console.
Schema v10 (applied by the apps at start) adds `entity_activity` and the lanes' `relevance` setting; v11 adds
`flow_stats` (hourly counts for the tracking-break alarms, 15 days); nothing to run.
After the first deploy of schema v9 (order health, 004/FR-049), run `platform-tools views rebuild` once: it adds
`health` to order views written before it, corrects running orders that missed an SLA, and stamps each record with
its order's `orderHealth` (safe to re-run: a second run reports 0). Until then the console derives health from each
record's status: the tiles are right, but an Orders filter matches records rather than whole orders, so a tile can
open an order it counted elsewhere.
Rolling: a failing health check stops the rollout with the old version serving. Roll back: `cf rollback <app>`.

### Scale the engine
Fixed count. Threads = `engine_instances × engine_consumers`, at most 96 (the journey topic's partitions).
Change `vars/<env>.yml` and push. More threads only help while MongoDB keeps up (watch MongoCommandsSlow).

### Pause a lane
Set `enabled: false` for the lane in the lanes file and `platform-tools lanes apply --file=...`. The processor stops
reading that topic within 30 seconds; its committed offset stays, so re-enabling resumes where it stopped.

### Publish a configuration fix
Workflow Studio (Admin → Workflows) → publish; the apps load it within 30 seconds. To correct orders already
processed with the wrong rule: Admin → Replay (dry-run, check, apply). Replay never sends Teams alerts.
**A new milestone on a task that was untracked:** on `ENFORCE` lanes that task's earlier events were never stored, so
replay cannot fill the step in for orders that already passed it (it shows Not started on them); new orders are fine.
Those events are in the ClickHouse archive for a re-ingest (spec 006b, not built yet).

### Stop untracked tasks at the processor (per lane, 003/FR-019)
Every lane starts in `MEASURE`: everything goes to the engine and the processor counts what a workflow needs.
1. After a week of real traffic: `platform-tools lanes report --lane=<id>` shows "needed by a workflow N, untracked
   tasks M (x% of events)" and why events are needed (trigger, fallout, failure, cancel, process).
2. Check the untracked share against what you expect from the workflows; a surprisingly high share usually means a
   task is missing from a workflow, so fix the workflow first.
3. Add `"relevance": "ENFORCE"` to the lane in the lanes file and `platform-tools lanes apply --file=...`. Within 30
   seconds untracked events stop at the processor: archived, their process still registered, their order's last
   activity kept in `entity_activity`; nothing else of them is stored. `lanes report` then shows "stopped here".
4. To undo, set `MEASURE` again. Nothing is lost while `ENFORCE` was on except the untracked events in MongoDB, which
   remain in the archive.

Switch a lane to `ENFORCE` only once the tracking-break alarms below have learned (3 days of `flow_stats`; until then
they say "still learning"), so a task renamed at the source is caught.

### A tracking-break alarm fired (005/FR-085..FR-087)
These say tracking itself broke, not that an order is late. All three are built-in rules (Admin → Anomaly rules):
thresholds and parameters are editable, every change is audited.

| Alarm | Where | What it means | What to do |
|---|---|---|---|
| **Workflow step no longer seen** | System health; pages at 100% | A step's start or complete trigger matched far fewer events than at the same hours on the last 7 days (100%: none). Almost always the OMS renamed the task or changed the payload field the trigger reads, or the trigger was just edited | `platform-tools lanes report --lane=<id>`: the untracked share is usually up too. Find the new task name in the raw archive (ClickHouse `raw_events`, last hours, that process), fix the trigger in Studio (dry-run against a recent event), publish. Then replay the orders that passed the step meanwhile; on an `ENFORCE` lane their events need the re-ingest (006b) |
| **Untracked events changed sharply** | System health; warns only | A lane's share of events no workflow tracks moved by 15 points or more | Up: new or renamed OMS tasks; check whether a tracked one is among them (the alarm above). Down: a new step started being tracked; nothing to do |
| **Orders stalled between steps** | Overview Attention; pages at 25 after one step | Orders finished a step, the next never started, and nothing has happened for 4 hours | Open the step group: if one step dominates, the hand-off after it is broken (the next step's start trigger, or the OMS). Single orders: work them like stuck orders |

A planned change of a trigger or an OMS release can fire the first two once; acknowledge them, they clear by themselves
after `windowHours` (3) once the counts are back to usual.

### Rotate a secret
Write the new value in Vault (`secret/jeopardy/<env>/<app>`), then `cf restart <app>` (rolling: `cf restart <app>
--strategy rolling`). AppRole secret-ids: create a new one, `cf update-user-provided-service jeopardy-<app>-vault`,
restart, then revoke the old one.

## Go-live checklist (LIVE from day one)

Tick each with evidence in the go-live ticket. All must be done before lanes go LIVE. Component by component, what
each one needs and why it matters: [production readiness](../production/PRODUCTION_READINESS_AND_ARCHITECTURE_JUSTIFICATION.md).

| # | Gate | How to check |
|---|---|---|
| 1 | Vault paths, policies and AppRoles for prod | `deploy/vault/README.md`; each app logs `Vault` login OK on start |
| 2 | `jeopardy-<app>-vault` services in the prod space | `cf services` |
| 3 | MSK: Jeopardy topics created, ACLs for each app (read sources, write journey and notifications) | `platform-tools topics --dry-run`; `platform-tools lanes acl-request` |
| 4 | MongoDB: one user per app with `readWrite` and `dbAdmin` on `jeopardy` (each app applies the schema at start), schema applied | engine start log `MongoDB schema vN applied` |
| 4a | **MongoDB point-in-time backups of `jeopardy` confirmed by the DBA team** | backup policy in the ticket |
| 4b | After the first deploy of schema v9: `platform-tools views rebuild` (a second run reports 0) | command output in the ticket |
| 5 | **MongoDB latency from CF (001/SC-003)** within budget at 10× signal (2,500 events/s) | `platform-tools bench` on CF, result in the ticket. **Not run yet.** |
| 6 | ClickHouse schema (`db/clickhouse/init.sql`) applied, including the latest `ALTER`s | `DESCRIBE jeopardy.milestone_telemetry` shows `breach_outcome` |
| 7 | Three apps healthy after `push.sh` | `cf apps`; Grafana shows all three `up` |
| 8 | Monitoring scrapes the apps and alert rules are loaded | Prometheus targets page; `promtool check rules` |
| 9 | Teams: a **pilot channel** with one alert rule; "Send test card" works | Admin → Integrations |
| 10 | **Azure AD: app registration, redirect `https://<console_route>/login/oauth2/code/azure`, app roles Jeopardy.Read/Write/Admin assigned. Nobody can sign in without it (the local login is off in shared environments)** | sign in as each role |
| 10a | Adapters: `redactPaths` reviewed for every LIVE topic (READ users can open stored events in the History tab) | Studio → adapters, reviewed by security |
| 10b | 10× load test and failure drills passed (spec 007b) | results in the ticket |
| 11 | Lanes applied as LIVE for the MVP topics; configuration published | `platform-tools lanes list`; Admin → Workflows |
| 12 | Smoke: an order flows end to end and shows on Overview and in Orders | the first real orders after go-live |
| 13 | After one week: point the alert rules at the real Teams channels | Admin → Integrations |
