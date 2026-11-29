# Local development setup

Everything runs on your machine in Docker, with one script: [`scripts/dev.sh`](../../scripts/dev.sh). Nothing local touches AWS MSK, Vault or the enterprise MongoDB.

## What you need

| Tool | Version | Used for |
|---|---|---|
| Docker Desktop or Docker Engine, with Compose v2 | current | the local stack, and the integration tests (Testcontainers) |
| Java | 21 | building and running the Java modules |
| Maven | 3.9+ | builds and tests |
| Node.js | 18+ (22 tested) | the UI only |
| Python | 3.10+ | the spec traceability check |

Allow Docker at least 4 GB of memory.

Check everything at once:

```bash
./scripts/dev.sh doctor
```

It tells you exactly what's missing, and which ports (29092, 27017, 8123, 9000, 5432) are taken by something else.

## Start the stack

```bash
./scripts/dev.sh up          # about 40 s after the first image pull
./scripts/dev.sh status      # every check should say ok
```

`up` does the following:
1. Starts the containers and waits until each one is healthy.
2. Applies the MongoDB schema from `db/mongo/schema.json`, using the same script the DBAs run.
3. Runs the Postgres migrations for the current API.
4. Creates the OMS source topics.
5. Creates the Jeopardy topics with the real `platform-tools topics` command (from `infra/msk/topics.local.json`).

Optional extras:
- `--tools` adds Kafka UI on http://localhost:8085.
- `--bi` adds Grafana on http://localhost:3000.

| Service | Address | Production equivalent |
|---|---|---|
| Kafka (KRaft, plaintext) | `localhost:29092` | AWS MSK over TLS |
| MongoDB 6.0, single-node replica set | `mongodb://localhost:27017/?replicaSet=rs0&directConnection=true` | enterprise MongoDB 6.0 |
| ClickHouse | `http://localhost:8123`, user `jeopardy` / `jeopardy` | ClickHouse on VMs |
| Postgres | `localhost:5432/jeopardy`, user `jeopardy` / `jeopardy` | none: only the current API uses it, until spec 005 |

MongoDB runs as a replica set because the engine uses multi-document transactions, which a standalone server doesn't support. Use `directConnection=true` from your machine, so drivers and Compass don't try to resolve the container's internal host name.

## Run the apps

```bash
./scripts/dev.sh api      # current API on http://localhost:8080, local sign-in admin / admin123
./scripts/dev.sh ui       # React UI on http://localhost:5173, proxies /api to :8080
```

**Transition note:** Flink was removed in spec 002, and `jeopardy-engine` arrives in spec 004. Until then, the API and UI start and work, but nothing turns new Kafka events into journeys. The event simulator in `tools/event-simulator` can still publish to the source topics, for testing the event processor once it lands in spec 003.

## Tests

```bash
./scripts/dev.sh test          # quick: engine-core (pure Java, seconds) + UI unit tests
./scripts/dev.sh test all      # everything: every Java suite, the traceability check, UI type check and tests
./scripts/dev.sh bench 10      # 10 s MongoDB transaction benchmark against the local replica set
```

`test all` needs Docker: the integration tests start their own MongoDB 6.0 and Kafka containers through Testcontainers, separate from the dev stack.

Running one module directly:

```bash
mvn -B -f pom.xml -pl services/jeopardy-engine/engine-store -am verify
```

## Everyday commands

| Command | What it does |
|---|---|
| `./scripts/dev.sh schema` / `schema verify` | Re-apply, or check, the MongoDB schema after editing `db/mongo/schema.json` |
| `./scripts/dev.sh topics` | Create or check the Jeopardy topics |
| `./scripts/dev.sh logs mongo` | Follow one container's logs (`kafka`, `mongo`, `clickhouse`, `postgres`, …) |
| `./scripts/dev.sh build` | Build all Java modules without tests |
| `./scripts/dev.sh down` | Stop everything; data is kept |
| `./scripts/dev.sh reset` | Stop everything and **delete** local data (asks you to type `reset`) |

## Troubleshooting

| Symptom | Fix |
|---|---|
| `doctor` says a port is taken | Stop the other process, or set the port in `.env` (copy `.env.example`): `MONGO_PORT`, `KAFKA_EXTERNAL_PORT`, `CLICKHOUSE_HTTP_PORT`, `POSTGRES_PORT`. |
| ClickHouse fails with `error setting rlimits` | Your Docker host doesn't allow raising the open-file limit. Set `CLICKHOUSE_NOFILE=20000` in `.env`. |
| `doctor` misreads the Java version | Fixed: it reads the `version "…"` line, so `JAVA_TOOL_OPTIONS` output no longer confuses it. If it still fails, check that `java -version` reports 21. |
| Integration tests say "Could not find a valid Docker environment" | Start Docker. On Docker 29+ you need Testcontainers 1.21+, which this repo already uses. |
| MongoDB stays "unhealthy" | `./scripts/dev.sh logs mongo`. The health check also initiates the replica set on first start, which takes a few seconds. |
| A clean slate | `./scripts/dev.sh reset --yes && ./scripts/dev.sh up` |

## Where things are

| Path | What |
|---|---|
| `services/jeopardy-engine/engine-core` | Pure journey logic: adapters, workflows, journey engine, ETA scorer |
| `services/jeopardy-engine/engine-store` | MongoDB data access and the per-event transaction |
| `services/jeopardy-api`, `apps/jeopardy-ui` | The current API and UI. They become `jeopardy-console` in spec 005. |
| `tools/platform-tools` | Latency benchmark and topic provisioning |
| `db/mongo` | Schema definition and the mongosh apply/verify script |
| `specs/` | Specs per phase; start with `specs/README.md` |
