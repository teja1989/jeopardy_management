# Jeopardy Management

Tracks every order journey against its SLAs, raises jeopardy and fallout work, and pages the right team before a customer
notices. Built as **Jeopardy Engine v2** ([ADR-016](./docs/architecture/adr-016-jeopardy-engine-v2.md)): three Spring Boot
apps on Cloud Foundry with AWS MSK (TLS), MongoDB 6.0, ClickHouse on VMs and Vault, delivered spec by spec from
[`specs/`](./specs/README.md).

```mermaid
flowchart LR
  SRC["OMS source topics<br/>(MSK)"] --> EP["jeopardy-event-processor<br/>noise filter · adapters ·<br/>journey key"]
  EP -->|"journey-events.v1<br/>keyed by journey"| ENG["jeopardy-engine<br/>one MongoDB transaction<br/>per event · SLA timers"]
  EP -.->|raw archive| CH[("ClickHouse")]
  ENG <--> MDB[("MongoDB 6.0")]
  ENG -->|"notifications.v1<br/>(outbox)"| CON["jeopardy-console<br/>API + React UI"]
  ENG -.->|analytics rows| CH
  CON <--> MDB
  CON -.-> CH
  CON --> P["Browser (live SSE)<br/>Microsoft Teams"]
```

**How an event flows.** The event processor reads each OMS topic through its own lane, drops Flowable noise (about
95% of 40M messages a day), maps the payload with the topic's adapter and finds the order it belongs to. It publishes
a compact canonical event keyed by that order, so each order's events are applied in order on one engine thread. The
engine applies each event in one MongoDB transaction: milestones, SLA timers (in event time), fallouts routed to a
team, the console's read model and an outbox. The outbox then sends live updates and Teams alerts through Kafka to the
console, and history rows to ClickHouse for dashboards. ClickHouse is never on the path: if it is down, journeys and
alerts carry on. The full walk-through, with the components inside each app, how an order's state is decided and what
happens when something fails: **[docs/architecture/how-it-works.md](./docs/architecture/how-it-works.md)**.

## Run it locally

```bash
./scripts/dev.sh doctor     # checks Docker, Java 21, Maven, Node and free ports
./scripts/dev.sh up         # Kafka, MongoDB 6.0 (+ schema), ClickHouse; creates topics
./scripts/dev.sh status     # everything should say ok
./scripts/dev.sh lanes      # publish config/ (MongoDB wins over YAML) and apply the local topic lanes
./scripts/dev.sh processor  # jeopardy-event-processor on :8081; then ./scripts/dev.sh produce sends samples
./scripts/dev.sh engine     # jeopardy-engine on :8082: journeys, SLA timers, fallouts, notifications, analytics
./scripts/dev.sh console    # jeopardy-console with the UI on :8083, sign in admin / admin123 (local only)
./scripts/dev.sh ui         # UI dev server on :5173, proxied to the console
./scripts/dev.sh test       # quick tests; "test all" runs every suite
```

Full guide: [docs/development/local-setup.md](./docs/development/local-setup.md). How work is planned and verified: the
[constitution](./.specify/memory/constitution.md) and the [spec roadmap](./specs/README.md).

## Layout

| Path | What it is |
|---|---|
| `services/jeopardy-engine/event-processor` | Reads source topics, applies adapters, routes events to journey lanes (spec 003) |
| `services/jeopardy-engine/engine-app` | Journey engine: milestones, watermark-gated SLA timers, fallouts, outbox, ClickHouse writer (specs 004, 005) |
| `services/jeopardy-engine/engine-core`, `engine-store` | Pure engine logic and its MongoDB stores (spec 002) |
| `services/jeopardy-console` | Console API and UI host: Azure AD sign-in, journeys, fallouts, Workflow Studio, analytics, Teams alerts, incidents, assistant (spec 005) |
| `apps/jeopardy-ui` | React UI, built into the console |
| `tools/platform-tools` | CLI: schema, topics, `config publish`, archive, `views rebuild` |
| `config/` | Default workflow YAML; MongoDB (Workflow Studio) takes precedence, see [config/README.md](./config/README.md) |
| `db/mongo`, `db/clickhouse` | MongoDB schema (applied at startup) and ClickHouse DDL |
| `deploy/vault` | Vault layout and policies: connection settings and secrets per environment |
| `services/jeopardy-ml` | Survival-model training and ONNX export |

## Configuration in production

Connection settings (MSK bootstrap servers and truststore, MongoDB URI, ClickHouse URL and credentials, Azure AD and
Azure OpenAI keys) live in Vault under `secret/jeopardy/<env>/...`. Pointing an app at another cluster is a Vault change
and a `cf restart`, not a rebuild. Business configuration (workflows, adapters, teams, routing, alert channels) lives in
MongoDB and is reloaded at runtime.

## Documentation

| Read | For |
|---|---|
| [How it works](./docs/architecture/how-it-works.md) | Components, event flow, how an order's state is decided, failure handling |
| [ADR-016](./docs/architecture/adr-016-jeopardy-engine-v2.md) | Why this architecture, scaling limits, decisions |
| [Where data lives](./docs/architecture/data-stores.md) | Which store (MongoDB, ClickHouse, Kafka) each screen reads and writes |
| [Companion journeys](./docs/architecture/companion_journey_model.md), [fallout routing](./docs/architecture/fallout_routing.md) | Two domain models in depth |
| [Local setup](./docs/development/local-setup.md) | Running and testing everything on your machine |
| [Production readiness](./docs/production/PRODUCTION_READINESS_AND_ARCHITECTURE_JUSTIFICATION.md) | Every component, its importance, what to configure, go-live blockers, accepted risks |
| [Runbook](./docs/operations/runbook.md), [alerts](./docs/operations/alerts.md) | Deploying, operating, on-call, go-live checklist |
| [Specs](./specs/README.md), [constitution](./.specify/memory/constitution.md) | What each phase delivers and the rules every change follows |

Documents marked "Superseded by ADR-016" describe the v1 design (Flink, PostgreSQL, Valkey, Kubernetes) and are kept
for history only.

