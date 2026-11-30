# How Jeopardy works

> New here? Start with the [C4 architecture guide](./c4/README.md): context, containers and components, one level at a
> time. This page is the detailed walk-through behind it.

The current architecture (Jeopardy Engine v2, [ADR-016](./adr-016-jeopardy-engine-v2.md)) in one place: the components,
how an event travels from an OMS topic to a screen and a Teams card, how an order's state is decided, and what happens
when something fails. Why it is built this way is in ADR-016; which store serves which screen is in
[data-stores.md](./data-stores.md); how to run and operate it is in the [runbook](../operations/runbook.md).

## 1. The system at a glance

![Jeopardy Engine v2: components and event flow](./architecture-v2.svg)

*Source of the picture: [`architecture-v2.svg`](./architecture-v2.svg), plain SVG, edit it as text when the architecture changes.*

Solid lines are on the journey path: if one stops, processing pauses and resumes where it stopped. Dotted lines are
off it: ClickHouse being down never delays a journey or a page.

| Piece | What it does | Runs as |
|---|---|---|
| **jeopardy-event-processor** | Reads every OMS topic, drops noise, maps each event with its topic's adapter, finds its journey, publishes a compact canonical event; archives the raw payload | CF app, scaled by source partitions |
| **jeopardy-engine** | Applies each canonical event to its journey in one MongoDB transaction; fires SLA timers; delivers the outbox; writes analytics; runs replays | CF app, up to 96 consumer threads in total |
| **jeopardy-console** | REST API, sign-in (Azure AD), the React UI, live updates (SSE), Teams alerts, anomaly rules, Workflow Studio, replay requests, assistant | CF app, stateless |
| **engine-core** | Pure Java, no I/O: adapters, workflows (blueprints), the `JourneyEngine` state machine, health rules, ETA model | Library in processor and engine |
| **engine-store** | MongoDB stores and the unit of work around `JourneyEngine`; replay; ClickHouse HTTP | Library in processor, engine, CLI |
| **platform-tools** | CLI: schema, topics, lanes, `config publish`, archive backfill, `views rebuild` | Run by the platform team |
| **MongoDB** | Every journey's current state, its events, timers, fallouts, cases, the console's read model, configuration | Enterprise cluster |
| **ClickHouse** | History for dashboards and the raw payload archive | VMs |

## 2. Inside each app

```mermaid
flowchart LR
  subgraph EP["1 · jeopardy-event-processor"]
    direction TB
    LM["LaneManager<br/>one consumer group per topic,<br/>lanes re-read every 30 s"] --> LW["LaneWorker<br/>poll a batch"]
    LW --> BP["BatchProcessor<br/>adapt · ids · journey key"]
    BP --> JKR["JourneyKeyResolver<br/>business key, else walk<br/>parent processes (depth 6)"]
    BP --> PUB["KafkaCanonicalPublisher<br/>wait for every ack,<br/>then commit offsets"]
    BP --> AS["ArchiveSink → RawArchiveWriter<br/>after commit, off the thread"]
    CRW["CorrelationRetryWorker<br/>parked 'parent not known yet'<br/>events, up to the lane's window"]
    ACU["ArchiveCatchUpWorker<br/>re-reads offset gaps<br/>when ClickHouse returns"]
  end
  subgraph ENG["2 · jeopardy-engine"]
    direction TB
    JC["JourneyConsumer<br/>one thread per partition"] --> UOW["JourneyUnitOfWork<br/>one MongoDB transaction"]
    UOW --> JEN["JourneyEngine (engine-core)"]
    UOW --> SE["side effects in the same tx:<br/>FalloutStore · CaseStore ·<br/>EntityViewStore · OutboxStore"]
    WT["WatermarkTracker<br/>global event-time watermark"] --> TS["TimerScheduler<br/>fires due SLA timers"]
    TS --> UOW
    OR["OutboxRelay<br/>alerts, live updates, signals → Kafka"]
    AW["AnalyticsWriter<br/>analytics rows → ClickHouse"]
    PRW["ProcessingRetryWorker<br/>failed events, backing off"]
    RW["ReplayWorker<br/>approved replays"]
  end
  subgraph CON["3 · jeopardy-console"]
    direction TB
    API["REST controllers<br/>journeys · fallouts · analytics ·<br/>admin · replay · incidents"]
    NF["NotificationFanout → SseHub<br/>no consumer group, from the end"]
    AC["AlertConsumer → Teams<br/>one shared group, deduped"]
    AN["AnomalyService<br/>rules every 60 s, one instance"]
    UI["React UI (built into the jar)"]
  end
  EP -->|"journey-events.v1"| ENG
  ENG -->|"notifications.v1"| CON
```

Every background worker in the engine and the processor claims its work with a **lease** in MongoDB, so any number of
instances can run and each item is handled by one of them at a time. A lease that expires (instance died) is picked up
by another.

## 3. How an event flows

The numbered path of one OMS event, for example "task_payment_auth completed" on order ORD-1:

```mermaid
sequenceDiagram
  autonumber
  participant OMS as OMS topic
  participant EP as event-processor
  participant JE as journey-events.v1
  participant ENG as engine
  participant M as MongoDB
  participant NT as notifications.v1
  participant CON as console
  participant B as Browser / Teams
  OMS->>EP: raw event (no key)
  EP->>EP: noise filter, adapter → canonical event
  EP->>M: parent-process lookup (if no business key)
  EP->>JE: publish, key = journey (ORD-1)
  EP->>EP: commit source offsets after every ack
  JE->>ENG: in order per journey
  ENG->>M: BEGIN tx: journey_events insert (dup _id → skip)
  ENG->>ENG: JourneyEngine.apply → milestones, health, timers, fallouts
  ENG->>M: journeys (version check), sla_timers, fallouts, jeopardy_cases, entity_views (+ orderHealth), outbox · COMMIT
  ENG->>NT: OutboxRelay: live update (+ alert if paging)
  NT->>CON: NotificationFanout / AlertConsumer
  CON->>B: SSE delta to open screens · Teams card for alerts
```

1. **Read.** The processor reads each source topic through its own **lane** (a document in `topic_lanes`, so a new
   topic needs no deploy). Flowable noise is dropped first, about 95% of raw traffic.
2. **Normalise.** The topic's **adapter** (configured in Workflow Studio) maps the payload to a canonical event: event
   type, entity key, task, error code, process ids, attributes.
3. **Find the journey.** A business key gives the journey directly. Otherwise the resolver walks up Flowable parent
   processes in `process_registry`. If the parent is not known yet, the event is parked as a CORRELATION dead letter
   and retried (1 s, 2 s, 5 s … then every 10 min) until its lane's window ends; then it waits for a person.
3b. **Keep only what a workflow needs** (003/FR-019). An event goes on only if it matches a start, complete or fail
   trigger of a milestone template, or is a fallout, a failure, a cancellation, or a process start or end. A task no
   workflow tracks is *untracked*: it has already been archived (step 5) and has registered its process, so later events
   still find their order; on an `ENFORCE` lane it stops here and only its order's last-activity time is kept
   (`entity_activity`, one bulk write per batch), which the stuck-order rule reads. Lanes start in `MEASURE`, which
   sends everything and counts what would be stopped (`platform-tools lanes report`). Proved by a test that runs the
   sample orders with and without the untracked events and gets identical results.
   On live lanes the processor also counts, per hour, the events matching each step's start and complete trigger and
   each lane's needed and untracked events (`flow_stats`, 003/FR-051), whatever the lane's setting. The console's
   tracking-break alarms compare the last hours with the same hours on earlier days (section 6).
4. **Publish.** The canonical event (about 1 KB) goes to `jeopardy.journey-events.v1`, keyed by journey, so all events
   of one order land on one partition, in order, on one engine thread. Source offsets are committed only after every
   publish is acknowledged: a crash re-reads, and the engine drops the duplicate.
5. **Archive.** After the commit, the raw payload (redacted) goes to ClickHouse `raw_events` on another thread. If
   ClickHouse is down the offset range is recorded as a gap and re-read from Kafka later.
6. **Apply.** The engine runs one MongoDB transaction per event:
   - insert into `journey_events` with the event id as `_id` (a duplicate means it was already applied: skip);
   - `JourneyEngine` applies the workflow: starts or completes milestones, sets or cancels SLA timers, opens or
     resolves fallouts, works out health;
   - save the journey with a version check, the timers, the fallouts (with their routed team), jeopardy cases, the
     entity views the console reads, and outbox messages.

   A record that fails on its own is parked as a PROCESSING dead letter and retried with back-off; an infrastructure
   failure (MongoDB unreachable) stops the batch and retries it without committing offsets.
7. **Time passes.** SLA deadlines are **timers in event time**. `WatermarkTracker` keeps a global watermark (how far
   event time has reached on every partition); `TimerScheduler` fires timers that are due behind it, through the same
   unit of work. A stalled feed therefore never fires false breaches, and a replay judges SLAs exactly as live did.
8. **Deliver.** `OutboxRelay` sends committed outbox messages to Kafka: live updates and alerts to
   `jeopardy.notifications.v1`, cross-order signals (a companion order affecting its customer order) back to the journey
   topic. A message is marked sent only after Kafka acknowledged it: at least once, deduplicated downstream.
9. **Show.** Each console instance reads notifications without a consumer group and pushes deltas over SSE (25 s
   heartbeat) to open screens. Paging alerts are read through one shared group, so each Teams card is sent once
   (`alert_deliveries` dedupes a redelivery).
10. **Remember.** `AnalyticsWriter` drains analytics rows from the outbox into ClickHouse `milestone_telemetry` and
    `fallout_events` in batches with deduplication tokens, a few seconds behind. Dashboards read those; live screens never
    do.

## 4. How an order's state is decided

All of this lives in `engine-core` (`JourneyEngine`, `Health`), so live processing and replay give the same answer.

**Milestones.** A workflow (blueprint) lists the steps of an order or item type, each with start and complete triggers,
dependencies and an SLA (warning, jeopardy, breach). Events start and complete steps; out-of-order events (complete
before start) are handled.

**The four states users see** (`health`, stored on every milestone, item and order):

| State | Meaning |
|---|---|
| **On track** | In progress, within every deadline |
| **At risk** | In progress; a warning or jeopardy time passed, or nothing moved within the grace window after a fallout was fixed (`POST_FALLOUT_STALL`) |
| **Breached** | In progress; a breach deadline passed. An order that missed an SLA anywhere stays Breached until it closes |
| **Completed** | Finished; "late" noted when a step finished after its deadline |

Plus a grey **Not started**. On track, At risk and Breached all mean *in progress*; the order page says "In progress ·
Step n of m" beside the state, and why it is At risk or Breached.

**Fallouts are not a state.** A fallout (a failure raised by the OMS fallout BPMN) is a red badge beside the state. It
can come from any task in the workflow, configured as a milestone or not, so it is placed where the order is waiting:
on its own task's milestone if that is still open; otherwise on the step being waited on (same track first); otherwise
on the order. The reason (`placedBy`) is kept and shown. Resolving a fallout does not change the state: the clock does.

**One order, one state.** An order is made of records (the order and its items). Its state is the worst of its open
records, Breached if any of them missed an SLA, and it is stamped as `orderHealth` on every record, in the same
transaction. The Overview tiles count it and the Orders filters match it, so a tile opens exactly the orders it counts.

**Companions** (trade-ins, change orders) are their own journeys, linked to the customer order by cross-order signals,
with their own SLA ([companion_journey_model.md](./companion_journey_model.md)).

## 5. Configuration

Workflows, adapters, milestone templates, teams, routing rules, alert channels and anomaly rules are edited in the
console (Workflow Studio and Admin) and stored in MongoDB. Publishing writes a versioned bundle to
`config_publications`; the processor and the engine re-read publications on a schedule, without a restart. Every
published version stays loaded, so an order pinned to an old workflow version keeps working. `config/` holds the
default YAML that seeds an empty database ([config/README.md](../../config/README.md)).

Connection settings and secrets (MSK, MongoDB, ClickHouse, Azure AD, Azure OpenAI, Teams webhooks) come from Vault per
environment; nothing secret is in the repository or the manifests.

## 6. When something fails

| What fails | What happens | Data lost? |
|---|---|---|
| An event can't be mapped (bad payload, unknown adapter) | Parked as a dead letter with the reason; shown in System health | No: fix and retry |
| Parent process not known yet | Parked (CORRELATION) and retried automatically, then waits for a person | No |
| One event fails in the engine | Parked (PROCESSING), retried with back-off; the rest of the batch goes on | No |
| MongoDB unavailable | Processing pauses; offsets are not committed; resumes where it stopped | No |
| ClickHouse unavailable | Journeys, alerts and live screens carry on; analytics rows wait in the outbox; raw archive gaps are re-read from Kafka | No |
| An engine instance dies | Its partitions move to another instance; its leases (timers, outbox, retries) expire and are taken over | No |
| A feed stalls | The watermark stops, so no timer fires falsely; System health shows the stall | No |
| The OMS renames a task or changes a payload | The step it triggered never starts (on an `ENFORCE` lane its events now stop as untracked). **Workflow step no longer seen** (005/FR-085) pages within about 3 hours; **Untracked events changed sharply** (FR-086) warns on the lane. Fix the trigger in Studio, publish, replay | No: every event is in the raw archive; orders already past the step on an `ENFORCE` lane need the re-ingest (006b) |
| An order finishes a step and the next never starts | Nothing is running, so no SLA can breach. **Orders stalled between steps** (FR-087) lists them, grouped by the step they finished, after 4 hours without any event | No |
| An adapter or workflow bug | Fix it, publish, then **replay** the affected orders from `journey_events`: an admin reviews the diff and approves; false breaches close with an audit trail and nobody is re-paged | No |

## 7. Scale

About 40M raw messages a day (peak about 3,000/s) reach the processor, which scales with the sum of source partitions.
About 2M signal events a day (peak about 250/s) reach the engine, which scales to 96 threads and is bounded by MongoDB
transaction latency. Each event costs one transaction of about 7 MongoDB commands on average (read the journey, write it, log the event,
the outbox, the view, and any timers it changed); the order's other records are touched only when the order's state
changes. A test counts them and fails above 7.5 (004/FR-051). MongoDB's next step is sharding by `journeyKey`. Details and the
load-test plan: [ADR-016](./adr-016-jeopardy-engine-v2.md#scaling) and spec 007.

## 8. Where to go next

| You want to | Read |
|---|---|
| Know why it is built this way | [ADR-016](./adr-016-jeopardy-engine-v2.md) |
| Know which store a screen reads | [data-stores.md](./data-stores.md) |
| Run it on your machine | [local-setup.md](../development/local-setup.md) |
| Go to production: every component, its importance and settings | [production readiness](../production/PRODUCTION_READINESS_AND_ARCHITECTURE_JUSTIFICATION.md) |
| Operate it, handle an alert | [runbook.md](../operations/runbook.md), [alerts.md](../operations/alerts.md) |
| Change behaviour | the spec under [`specs/`](../../specs/README.md) first, then the code |
