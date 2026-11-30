# Jeopardy Management

Tracks every order journey against its SLAs, raises jeopardy and fallout work, and pages the right team before a customer
notices. Built as **Jeopardy Engine v2** ([ADR-016](./docs/architecture/adr-016-jeopardy-engine-v2.md)): three Spring Boot
apps on Cloud Foundry with AWS MSK (TLS), MongoDB 6.0, ClickHouse on VMs and Vault, delivered spec by spec from
[`specs/`](./specs/README.md).

```
source topics ──► jeopardy-event-processor ──► journey lanes ──► jeopardy-engine ──► MongoDB (journeys, fallouts, views)
   (MSK)            adapters, noise filter         (MSK)          SLA timers, outbox ──► notifications (MSK), ClickHouse
                                                                                              │
                                    browser ◄── jeopardy-console (UI, sign-in, studio, alerts, incidents, assistant)
```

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
