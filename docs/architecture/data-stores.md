# Where data lives: MongoDB, ClickHouse, Kafka

For the components and the end-to-end event flow see [how-it-works.md](./how-it-works.md).

Jeopardy Engine v2 ([ADR-016](./adr-016-jeopardy-engine-v2.md)) uses three stores. Each has one job.

| Store | Its job | On the journey path? | If it is down |
|---|---|---|---|
| **MongoDB** (6.0 replica set, database `jeopardy`) | The journey tracker: current state of every order, item and companion, its events, timers, fallouts, cases, configuration, users | **Yes.** Every event is applied in one MongoDB transaction | Processing pauses. Events wait in Kafka and nothing is lost; processing resumes where it stopped |
| **ClickHouse** (on VMs) | History for dashboards (one row per change, hourly aggregates) and the raw payload archive (audit, re-ingest) | **No.** Written after the fact, from the engine's outbox and the processor's archive | Journeys, orders, work queues, Overview, System health and Teams alerts keep working. Dashboards show "unavailable". Analytics rows wait in the outbox, and raw archive gaps are re-read from Kafka once ClickHouse is back |
| **Kafka** (MSK) | Moves events: OMS source topics in, canonical events per journey, notifications out | Yes, as transport. It stores nothing long-term for Jeopardy (7 days for journey events, 3 for notifications) | Nothing flows until it is back |

## How an event flows

```
OMS topics --Kafka--> event processor --+--> ClickHouse raw_events          (archive, off the path)
                                        +--> MongoDB lanes, process registry, dead letters
                                        +--Kafka journey-events--> engine
processor: events no workflow needs stop here on ENFORCE lanes (archived; last activity -> MongoDB entity_activity)
engine: ONE MongoDB transaction = journeys + journey_events + sla_timers + fallouts + jeopardy_cases + entity_views + outbox
outbox --> Kafka notifications --> console --> Teams          (alerts, live updates)
outbox --> analytics writer --> ClickHouse milestone_telemetry / fallout_events   (history, after the transaction)
```

## Feature by feature

| Feature (console area) | Reads | Writes | Notes |
|---|---|---|---|
| Orders: list, search, filters (On track, At risk, Breached, Completed, Fallout; "completed late") | MongoDB `entity_views` (`orderHealth`, the whole order's state on each record) | n/a | Real time |
| Order detail: progress, milestones, SLA deadlines, linked and account orders | MongoDB `entity_views`, `journeys`, `fallouts`, `jeopardy_cases` | n/a | |
| Order tab "History": every event once, what it changed, the stored event on click | MongoDB `journey_events` (the canonical event, already redacted), `entity_views`, config | n/a | Real time. The original OMS payload (ClickHouse `raw_events`) is for re-ingest and audit by the platform team, not shown here |
| Order "Progress" step detail: why a step is where it is, warning and breach times | MongoDB `entity_views` | n/a | |
| Work queues: fallouts, move to team, routing rules, teams | MongoDB `fallouts`, `routing_rules`, `teams` | MongoDB | |
| Incidents | MongoDB `fallouts`, `incidents` | MongoDB | |
| Overview (orders needing action, live breach counts), Admin System health, anomaly rules | MongoDB `entity_views`, `entity_activity`, `watermarks`, `outbox`, `dead_letters`, `topic_lanes`, `flow_stats` (hourly counts per step trigger and lane, 15 days, written by the processor) | MongoDB `anomalies`, `anomaly_rules` | Real time |
| Teams alerts | Kafka `jeopardy.notifications.v1` | MongoDB `alert_deliveries` | |
| Insights: executive summary, trends, bottlenecks, slice explorer, exports | **ClickHouse** `milestone_telemetry`, `fallout_events`, hourly aggregates | n/a | History. Live tiles on the same pages (open fallouts, queue sizes) read MongoDB |
| Assistant | MongoDB, plus ClickHouse aggregates for SLA trends | n/a | |
| Workflow Studio, publishing, config versions | MongoDB `adapters`, `milestone_templates`, `workflows`, `order_families`, `config_publications` | MongoDB | |
| Users, sign-in, alert channels and rules | MongoDB `users`, `notification_channels`, `alert_rules` | MongoDB | |
| Replay (006) | MongoDB `journey_events` | MongoDB (journey state), then ClickHouse rows replaced through the outbox | Rebuilds from MongoDB, never from ClickHouse |
| Re-ingest after an adapter fix (006b) | **ClickHouse** `raw_events` | Kafka, then MongoDB through the engine | The one case where ClickHouse feeds journeys, on demand by an admin |

## What is stored for which event

| Event | Raw archive (ClickHouse `raw_events`) | MongoDB `journey_events` and order state | Last activity (`entity_activity`) |
|---|---|---|---|
| Noise (event type filtered by the adapter) | only if the lane sets `archiveNoise` | no | no |
| A task no workflow tracks, `ENFORCE` lane | yes, 180 days | no | yes, 30 days |
| A task no workflow tracks, `MEASURE` lane (default) | yes | yes (counted as untracked) | no (the engine records it) |
| A milestone trigger, fallout, failure, cancellation, process start or end | yes | yes | no (the engine records it) |

## Rules of thumb

- **"Where is this order now?"** comes from MongoDB, always.
- **"How did we do last week?"** comes from ClickHouse.
- ClickHouse is never read to decide a milestone, an SLA or an alert.
- A number on the Overview and a number on an Insights chart can differ for a few seconds. The chart is filled after the transaction, by the analytics writer, every few seconds.
