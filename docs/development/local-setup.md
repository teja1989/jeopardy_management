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

It tells you exactly what's missing, and which ports are taken by something else: 29092, 27017, 8123 and 9000 for the containers (must be free), 8081, 8082,
8083 and 5173 for the apps (a warning). There is no PostgreSQL in v2.

## Start the stack

```bash
./scripts/dev.sh up          # about 40 s after the first image pull
./scripts/dev.sh status      # every check should say ok
```

`up` does the following:
1. Starts the containers and waits until each one is healthy.
2. Applies the MongoDB schema from `db/mongo/schema.json`, using the same script the DBAs run.
3. Creates the OMS source topics.
4. Creates the Jeopardy topics with the real `platform-tools topics` command (from `infra/msk/topics.local.json`).

Optional extras:
- `--tools` adds Kafka UI on http://localhost:8085.
- `--bi` adds Grafana on http://localhost:3000.

| Service | Address | Production equivalent |
|---|---|---|
| Kafka (KRaft, plaintext) | `localhost:29092` | AWS MSK over TLS |
| MongoDB 6.0, single-node replica set | `mongodb://localhost:27017/?replicaSet=rs0&directConnection=true` | enterprise MongoDB 6.0 |
| ClickHouse | `http://localhost:8123`, user `jeopardy` / `jeopardy` | ClickHouse on VMs |

MongoDB runs as a replica set because the engine uses multi-document transactions, which a standalone server doesn't support. Use `directConnection=true` from your machine, so drivers and Compass don't try to resolve the container's internal host name.

## Run the apps

```bash
./scripts/dev.sh lanes       # publish config/ (adapters, workflows) and apply config/lanes.local.json
./scripts/dev.sh processor   # jeopardy-event-processor on http://localhost:8081 (actuator user ops / password local)
./scripts/dev.sh engine      # jeopardy-engine on http://localhost:8082 (actuator user ops / password local)
./scripts/dev.sh console     # jeopardy-console with the UI on http://localhost:8083 (sign in admin / admin123, local only)
./scripts/dev.sh produce     # send the synthetic OMS samples in samples/oms to the source topics
./scripts/dev.sh scenario    # a full order: 5 handsets, each with a 60-day trade-in, through every system (see config/README.md)
./scripts/dev.sh ui          # React UI dev server on http://localhost:5173, proxies /api to the console on :8083
```

**See the event processor work:**

```bash
docker exec jeopardy-kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 \
  --topic jeopardy.journey-events.v1 --from-beginning --property print.key=true      # key = journey key
curl -s -u ops:local localhost:8081/actuator/lanes                                    # lane states, archive queue
java -jar tools/platform-tools/target/platform-tools-0.1.0-SNAPSHOT.jar lanes report --lane=flowable   # needs MONGODB_URI
```

Onboarding a topic locally is the same as in an environment: add an adapter YAML under `config/adapters/`, add a
lane to `config/lanes.local.json` (start with `"mode": "SHADOW"`), run `./scripts/dev.sh lanes`. The running processor
picks both up within 30 seconds; check `lanes report`, then switch the lane to `LIVE` and apply again.
`lanes report` also shows how many of the lane's events a workflow needs and how many are untracked tasks; once that
looks right, add `"relevance": "ENFORCE"` to the lane so untracked tasks stop at the processor (003/FR-019).

**See the journey engine work** (after `processor`, `engine` and `produce`):

```bash
docker exec jeopardy-mongo mongosh --quiet jeopardy --eval 'db.journeys.find({}, {_id:1, version:1}).toArray()'
docker exec jeopardy-mongo mongosh --quiet jeopardy --eval 'db.watermarks.find().toArray()'    # per partition + global
docker exec jeopardy-kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 \
  --topic jeopardy.notifications.v1 --from-beginning --property print.key=true      # live updates and alerts
curl -s -u ops:local localhost:8082/actuator/health                                   # consumers, watermark lag
```

SLA timers fire behind the event-time watermark: with local traffic stopped, every partition goes idle after
5 minutes and the watermark then follows the wall clock minus 2 minutes. For a quicker loop, start the engine with
`WATERMARK_IDLE_TIMEOUT=20s ./scripts/dev.sh engine`.

**The console (spec 005)** serves the UI and the API on MongoDB. Locally it signs you in with `admin` / `admin123`
(the `local` profile only; every other environment uses Azure AD). `./scripts/dev.sh ui` still runs the Vite dev server
on :5173 for UI work and proxies `/api` to the console. After UI changes, `./scripts/dev.sh console --rebuild`.

If your local journeys were written before the console's read model existed (an engine run from spec 004), build the
missing views once:

```bash
MONGODB_URI='mongodb://localhost:27017/?replicaSet=rs0&directConnection=true' \
  java -jar tools/platform-tools/target/platform-tools-0.1.0-SNAPSHOT.jar views rebuild
```

**Workflow Studio** edits adapters, templates and workflows in MongoDB (ADMIN). Publishing validates the whole bundle
and records who published it; the processor and engine pick it up within 30 seconds. MongoDB takes precedence over the
YAML in `config/` (see `config/README.md`); download the active config as YAML from the studio to commit it.

**Dashboards** read ClickHouse, which the engine fills from its outbox (`analytics.writer-enabled`, on locally). Live
counts (open fallouts, queues) read MongoDB.

**Overview** is the landing page, for users. "Orders needing action" lists, HIGH first and refreshed every 30 s,
milestones breached and still open, orders stuck in a milestone (overdue by half its SLA with no event since,
judged on event time), orders with no milestone started 30 minutes after arrival, and admins' custom order rules
(e.g. "port-ins in fallout over 50"). **Admin → System health** holds the platform checks users never see: the
engine falling behind, new dead letters, undelivered alerts or analytics rows, live source lanes gone silent, and
orders no workflow matched. ADMIN tunes every threshold under Admin → Anomaly rules; HIGH pages Teams once per rule.
Locally, lanes with no samples show as "source topic silent" after an hour on System health; that is expected.
Admin → Anomaly rules → "Check now" runs the checks immediately (they run every minute).

**Incidents** group fallouts with the same step and error (3+ orders in 10 minutes, at twice the previous hour's rate)
into one incident with one Teams card; order alerts for that pattern are suppressed while it is open. Locally,
`POST /api/v1/incidents/simulate` (ADMIN) creates a synthetic one; it is disabled in every other environment.

**Replay** (Admin → Replay; anyone signed in can dry-run) rebuilds orders from their stored events on the latest
published configuration, after a workflow or SLA fix. The engine runs the dry-run (every 5 s it picks up waiting
jobs); the screen shows per-order differences and breaches closed or added. An admin applies it: entity state, timers,
views and fallouts are replaced in one transaction per journey, open cases whose breach no longer exists close as
`REPLAY_CORRECTED`, nothing is sent to Teams, and the journey's ClickHouse rows are replaced and the hourly aggregates
recomputed. If a newer configuration is published between dry-run and apply, the apply fails and asks for a new
dry-run. Orders older than the 90-day stored-event retention are refused. To try it locally: publish a wrong SLA from a
copy of `config/` (`platform-tools config publish --dir=<copy> --force`), run `./scripts/dev.sh scenario`, publish
`config/` again with `--force`, then replay the order from the Replay screen.

**SLA outcome.** A milestone is **breached** when its hard-max deadline passes before it completes, judged in event
time. The breach is kept after it completes, so Orders can filter "Breached · still open" and "Breached · completed
late" (no milestone needs choosing; choosing one narrows it). A completion that arrives after the deadline, before
the breach timer fired, still counts as breached; it opens a case that closes at once (`COMPLETED_AFTER_BREACH`)
and pages nobody. The Overview shows live counts of milestones breached and still open by milestone, team
(from the routing rules) and order type, read from MongoDB; Admin → Anomaly rules → "Milestones breached and still
open" pages Teams at HIGH (default 20 for one milestone). See `docs/architecture/data-stores.md` for which store
serves what.

**History** (order view tab) lists every event of the order once, newest first, with what it changed in words
("Order Payment Capture → Completed") and the stored event on click (MongoDB `journey_events`, already redacted). Why each step is where it is
(waiting for a dependency, at risk, breached, finished late) is a sentence in the Progress tab's step detail, beside
its warning and breach times.

**The assistant** needs Azure OpenAI: set `AZURE_OPENAI_ENDPOINT` (https), `AZURE_OPENAI_DEPLOYMENT` and
`AZURE_OPENAI_API_KEY` before `./scripts/dev.sh console`; in an environment the key is in Vault
(`secret/jeopardy/<env>/console`, `azure-openai-api-key`). Without them it says it is not configured.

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
| `./scripts/dev.sh logs mongo` | Follow one container's logs (`kafka`, `mongo`, `clickhouse`, …) |
| `./scripts/dev.sh build` | Build all Java modules without tests |
| `./scripts/dev.sh down` | Stop everything; data is kept |
| `./scripts/dev.sh reset` | Stop everything and **delete** local data (asks you to type `reset`) |

## Troubleshooting

| Symptom | Fix |
|---|---|
| `doctor` says a port is taken | Stop the other process, or set the port in `.env` (copy `.env.example`): `MONGO_PORT`, `KAFKA_EXTERNAL_PORT`, `CLICKHOUSE_HTTP_PORT`, `CLICKHOUSE_NATIVE_PORT`. `dev.sh` reads the same file, so the apps follow. |
| ClickHouse fails with `error setting rlimits` | Your Docker host doesn't allow raising the open-file limit. Set `CLICKHOUSE_NOFILE=20000` in `.env`. |
| `doctor` misreads the Java version | Fixed: it reads the `version "…"` line, so `JAVA_TOOL_OPTIONS` output no longer confuses it. If it still fails, check that `java -version` reports 21. |
| Integration tests say "Could not find a valid Docker environment" | Start Docker. On Docker 29+ you need Testcontainers 1.21+, which this repo already uses. |
| MongoDB stays "unhealthy" | `./scripts/dev.sh logs mongo`. The health check also initiates the replica set on first start, which takes a few seconds. |
| A clean slate | `./scripts/dev.sh reset --yes && ./scripts/dev.sh up` |
| ClickHouse inserts fail with `MEMORY_LIMIT_EXCEEDED` | Fixed in spec 003 (local limit raised to 1 GB). Journeys are unaffected either way; the processor re-archives what it missed once ClickHouse accepts writes. |
| `raw_events` has no `lane_id` / `source_offset` columns | Your ClickHouse volume predates spec 003 (the init script only runs on a new volume). Apply the idempotent changes: `grep '^ALTER TABLE jeopardy.raw_events' db/clickhouse/init.sql \| docker exec -i jeopardy-clickhouse clickhouse-client -u jeopardy --password jeopardy --multiquery` |

## Where things are

| Path | What |
|---|---|
| `services/jeopardy-engine/engine-core` | Pure journey logic: adapters, workflows, journey engine, ETA scorer |
| `services/jeopardy-engine/engine-store` | MongoDB data access and the per-event transaction |
| `services/jeopardy-engine/event-processor` | `jeopardy-event-processor`: lanes, journey keys, re-key publish, dead letters, raw archive |
| `config/lanes.local.json`, `samples/oms` | Local topic lanes; synthetic OMS samples with their expected canonical events |
| `services/jeopardy-console`, `apps/jeopardy-ui` | The console (API, sign-in, studio, alerts, incidents, assistant) and the UI it serves |
| `tools/platform-tools` | Latency benchmark, topic provisioning, `lanes`, `config publish`, `archive status/backfill` |
| `db/mongo` | Schema definition and the mongosh apply/verify script |
| `specs/` | Specs per phase; start with `specs/README.md` |
