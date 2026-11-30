# Jeopardy architecture, the C4 way

New to Jeopardy? Read this page top to bottom. It zooms in one level at a time, following the
[C4 model](https://c4model.com): **context** (what Jeopardy is and who it talks to), **containers** (the apps and data
stores it is made of), **components** (what is inside each app), then one event's journey and where everything runs
in production. Stop at the level you need:

| You are | Read up to |
|---|---|
| Manager, product, a team that sends or receives data | Level 1 |
| Ops, on-call, platform team, a new engineer on day one | Level 2, the event flow and the deployment |
| A developer changing one app | Level 3 for that app |

**How to read the pictures.** Dark blue figures are people. The bright blue box is Jeopardy; grey boxes are systems
other teams own. Mid blue boxes are Jeopardy's apps; pipes are Kafka topics; cylinders are databases; light blue boxes
are parts of one app. Every arrow says what flows and, in brackets, how (HTTPS, Kafka, MongoDB driver).

The pictures are generated from one model, [`workspace.dsl`](./workspace.dsl). To change one: edit the model, run
[`render.sh`](./render.sh) (needs Docker), commit both. Never edit the SVGs by hand.

---

## Level 1: System context

*What Jeopardy is, who uses it, and which systems it depends on.*

![Level 1: system context](./diagrams/1-SystemContext.svg)

**In one sentence:** the order systems (OMS) announce everything that happens to an order; Jeopardy follows every
order against its SLAs, shows each order's state to the people who look after it, and pages the right team in
Microsoft Teams before a customer notices a delay.

- **Operations users** watch orders and work fallouts (failed tasks) in their team's queue.
- **Managers** read the Overview tiles (On track, At risk, Breached, Completed) and the Insights trends.
- **Jeopardy admins** configure what Jeopardy tracks (workflows and SLAs per order type), who owns which failures
  (routing), where alerts go, and run replays after a configuration fix.
- **The platform team** deploys and operates it.
- **OMS** (Flowable-based order systems) is the only source of data: about 40 million messages a day on Kafka topics
  Jeopardy only reads.
- **Microsoft Teams** receives the paging cards. **Azure AD** signs people in. **Vault** holds connection settings and
  secrets. **Azure OpenAI** powers the optional assistant. **Monitoring** watches Jeopardy itself.

---

## Level 2: Containers

*The separately running apps and data stores inside Jeopardy, and how data moves between them.*

![Level 2: containers](./diagrams/2-Containers.svg)

Read it left to right: events come in from OMS on the left, become order state in the middle, and reach people on
the right.

| Container | Technology | Responsibility | Data it owns | If it stops |
|---|---|---|---|---|
| **jeopardy-event-processor** | Java 21, Spring Boot, Cloud Foundry | Reads every OMS topic, drops noise (about 95%), maps each event with its topic's adapter, finds the order, keeps only what a workflow needs, publishes one compact event per signal | process registry, lanes, parked events (in MongoDB) | Events wait in Kafka; nothing is lost |
| **jeopardy.journey-events.v1** | Kafka topic on AWS MSK, 96 partitions | Carries canonical events keyed by order, so one order's events stay in order on one engine thread | 7 days of canonical events | Nothing moves |
| **jeopardy-engine** | Java 21, Spring Boot, Cloud Foundry | Applies each event to its order in one MongoDB transaction: milestones, SLA timers, fallouts and their team, the read model, an outbox. Fires SLA timers. Sends alerts. Writes history to ClickHouse | order state (in MongoDB) | No new state or alerts; resumes where it stopped |
| **jeopardy.notifications.v1** | Kafka topic on AWS MSK, 12 partitions | Carries live screen updates and paging alerts to the console | 3 days | Screens stop updating live; alerts wait |
| **jeopardy-console** | Java 21, Spring Boot, React, Cloud Foundry | The web app: screens, API, sign-in, live updates, Teams cards, anomaly rules, Workflow Studio, replay requests, assistant | configuration, users, teams, routing, alert channels (in MongoDB) | People can't see or act; tracking goes on |
| **MongoDB** | MongoDB 6.0 replica set (enterprise) | The system of record: current state of every order, its events, timers, fallouts, the console's read model, configuration | all of the above | Processing pauses, resumes after |
| **ClickHouse** | ClickHouse on VMs | History for dashboards and the raw payload archive (180 days). Never on the path that decides a state or an alert | analytics history, raw archive | Insights show "unavailable"; nothing else is affected |
| **platform-tools** | Java 21 command line | Topics, lanes, schema, configuration publishing, backfills, the latency benchmark | none | Operators can't run those tasks |

**Three rules explain most of the design:**
1. **One order, one thread, one transaction.** Events are keyed by order, so they are applied in order; each event is
   one MongoDB transaction, so an order is never half-updated, and a repeated event is skipped by its id.
2. **Time is event time.** An SLA deadline fires when the events show that time has passed (the watermark), not by the
   server clock, so a delayed feed or a replay never invents a breach.
3. **ClickHouse is off the path.** Everything live comes from MongoDB; history is copied to ClickHouse afterwards.

---

## Level 3: Components

*What is inside each app. For developers; each box is a class or a small group of classes you can find in the code.*

### 3a. jeopardy-event-processor

![Level 3: event processor](./diagrams/3a-EventProcessor.svg)

| Component | Code | Job |
|---|---|---|
| LaneManager, LaneWorker | `processor/lane` | One consumer group per source topic, from `topic_lanes`; new topics without a deploy |
| BatchProcessor | `processor/pipeline/BatchProcessor` | The commit rule: adapt, resolve, write registry and dead letters, publish and wait for acks, then commit offsets |
| Adapters | `engine-core/adapter` | Noise filter, field mapping, PII redaction, from the published configuration |
| JourneyKeyResolver | `processor/pipeline/JourneyKeyResolver` | Business key first, else walks up Flowable parent processes |
| Relevance filter | `engine-core/engine/Relevance`, in `BatchProcessor` | Only milestone triggers, fallouts, failures, cancellations and process start/end go on; tasks no workflow tracks stop here on `ENFORCE` lanes, keeping only their order's last activity. Counts each step trigger's matches per hour for the tracking-break alarms |
| CanonicalPublisher | `processor/pipeline/KafkaCanonicalPublisher` | Publishes canonical events keyed by order |
| RawArchiveWriter, ArchiveCatchUpWorker | `processor/archive` | Raw payloads to ClickHouse after the commit; re-reads gaps from Kafka |
| CorrelationRetryWorker | `processor/retry` | Retries events whose parent process is not known yet |

### 3b. jeopardy-engine

![Level 3: engine](./diagrams/3b-Engine.svg)

| Component | Code | Job |
|---|---|---|
| JourneyConsumer | `engineapp/consume/JourneyConsumer` | One thread per partition; parks a failing event, pauses on infrastructure failure |
| JourneyUnitOfWork | `engine-store/JourneyUnitOfWork` | The single transaction per event (about 7 MongoDB commands) |
| JourneyEngine | `engine-core/engine/JourneyEngine`, `Health` | Pure workflow logic and the four states; the same code live and in replay |
| Side-effect stores | `engine-store/engine` | Fallouts with their team, cases, `entity_views` (the console's read model, with each order's health) |
| WatermarkTracker, TimerScheduler | `engineapp/time` | Event-time SLA timers, fired behind the watermark |
| OutboxRelay | `engineapp/outbox` | Alerts and live updates to Kafka, at least once |
| AnalyticsWriter | `engineapp/analytics` | History rows to ClickHouse, deduplicated |
| ProcessingRetryWorker, ReplayWorker | `engineapp/retry`, `engineapp/replay` | Retries; admin-approved rebuilds from stored events |
| Publications | `engineapp/consume/Publications` | Every published workflow version, read incrementally |

### 3c. jeopardy-console

![Level 3: console](./diagrams/3c-Console.svg)

| Component | Code | Job |
|---|---|---|
| Web UI | `apps/jeopardy-ui` | The screens; built into the console jar |
| Orders API | `console/journeys` | Orders, order and item pages, History, Overview tiles, search on indexes |
| Fallouts and routing API | `console/fallouts`, `console/incidents` | Work queues, moving fallouts, teams and rules |
| Insights API | `console/analytics` | Trends and exports from ClickHouse |
| Admin API | `console/admin`, `console/replay`, `console/anomalies` | Studio, integrations, users, anomaly rules, replay (ADMIN only) |
| Sign-in and roles | `console/auth` | Azure AD, session cookie, READ / WRITE / ADMIN on every endpoint |
| NotificationFanout, SseHub | `console/stream` | Live updates to open browsers |
| AlertConsumer, Teams connector | `console/alerts` | One card per alert, retried through short Teams outages |
| AnomalyService | `console/anomalies` | Rules every 60 s, including the tracking-break alarms (a step no longer seen, untracked share jumps, orders stalled between steps); pages once at HIGH |
| Assistant | `console/assistant` | Questions about orders, through Azure OpenAI |

---

## One event's journey

*How a single OMS event turns into a state on screen and, later, a Teams page.*

![Dynamic view: one event](./diagrams/4-EventFlow.svg)

1. OMS publishes "task completed" on its topic.
2. The processor finds which order it belongs to (from the process registry when the event has no order number).
3. It publishes a compact canonical event keyed by that order.
4. After that, it archives the raw payload in ClickHouse (off the path).
5. The engine receives the order's events in order.
6. One MongoDB transaction records the milestone, sets the next SLA timers, updates the order's view and adds outbox
   messages. The screens can show it now.
7. Later, if the next step is not done in time, its timer fires (in event time) and the engine publishes a breach
   alert and a live update.
8. The console reads them,
9. and sends a paging card to the team that owns the step.
10. A few seconds after each change, a history row reaches ClickHouse for Insights.

The same flow in more detail, with failure handling at every step: [how-it-works.md](../how-it-works.md).

---

## Deployment: production

*Where each container runs.*

![Deployment: production](./diagrams/5-Deployment.svg)

| Where | What runs there | Owner |
|---|---|---|
| Cloud Foundry, space `jeopardy-prod` | event processor × 3, engine × 3 (8 threads each), console × 2 | Jeopardy and platform team |
| AWS MSK | the two Jeopardy topics (and the OMS source topics) | Platform / OMS teams |
| Enterprise MongoDB | database `jeopardy` | DBA team |
| ClickHouse VMs | history and raw archive | Platform team |
| Vault | settings and secrets, one AppRole per app | Platform team |
| Microsoft cloud | Azure AD, Teams, Azure OpenAI | Identity and collaboration teams |

What to configure in each, and what must be done before go-live:
[production readiness](../../production/PRODUCTION_READINESS_AND_ARCHITECTURE_JUSTIFICATION.md).

---

## Words you will meet

| Word | Meaning |
|---|---|
| Order, item | A customer order and its line items; each is a record Jeopardy tracks |
| Journey | One order with its items, and companion orders linked to it |
| Milestone, step | One step of an order's workflow, with an SLA |
| SLA: warning, jeopardy, breach | The times after which a step is At risk, then Breached |
| On track, At risk, Breached, Completed | The four states users see, for steps, items and orders |
| Fallout | A failed task raised by the OMS; shown as a red badge on the step the order is waiting on, worked by its team |
| Workflow (blueprint), adapter | Configuration: the steps and SLAs of an order type; how to read one topic's payloads |
| Lane | One OMS topic Jeopardy reads, with its settings |
| Canonical event | The compact, normalised event Jeopardy publishes for each signal |
| Watermark | How far event time has reached on every partition; timers fire only behind it |
| Outbox | Messages written in the same transaction, delivered afterwards, so nothing is sent for a change that was not saved |
| Replay | Rebuilding orders from their stored events after a configuration fix (admins only) |
