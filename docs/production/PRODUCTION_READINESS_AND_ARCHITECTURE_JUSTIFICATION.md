# Production readiness

Jeopardy Engine v2 ([ADR-016](../architecture/adr-016-jeopardy-engine-v2.md)). How it works end to end:
[how-it-works.md](../architecture/how-it-works.md). How to operate it: [runbook.md](../operations/runbook.md).
*(The v1 version of this document, for Flink, PostgreSQL and a self-run Kafka cluster, is in git history.)*

## 1. Verdict

**The code is ready to deploy to production. The service is not ready to go live yet.** These go-live gates are
open, and each is outside the code:

| # | Blocker | Why it blocks | Owner |
|---|---|---|---|
| B1 | **Azure AD app registration and roles** (Jeopardy.Read / Write / Admin) | In production the console signs users in only through Azure AD; the local admin login is off. Without it nobody can sign in. | Identity team |
| B2 | **MongoDB latency from Cloud Foundry** at 10× signal load (`platform-tools bench`, 001/SC-003) | The engine's throughput is bound by MongoDB transaction latency on the shared enterprise cluster; it has never been measured from CF | Platform team |
| B3 | **10× load test and failure drills** (spec 007b) | Sizing (3 × 8 engine threads, 3 processors) is calculated, not proven | Jeopardy team |
| B4 | **MongoDB backups** confirmed for database `jeopardy` (point-in-time) | Journey state lives only there | DBA team |
| B5 | Production values in `deploy/cloudfoundry/vars/prod.yml` (`CHANGE_ME`: Vault address, console route, Azure tenant and client IDs) | `push.sh` refuses to deploy until they are set | Platform team |

Everything else on the [go-live checklist](../operations/runbook.md#go-live-checklist-live-from-day-one) is a setup
step with instructions. Accepted risks that do not block go-live are in section 5.

## 2. Components and their importance

**Importance:** **Critical** = orders stop being tracked or alerted if it is down. **High** = a major feature stops,
tracking goes on. **Medium** = a supporting feature degrades. **Low** = convenience.

| Component | What it does | Importance | If it is down | What to configure | Where | Status |
|---|---|---|---|---|---|---|
| **AWS MSK: OMS source topics** | Every OMS event (≈40M/day, peak ≈3,000/s), owned by the OMS teams | Critical | Nothing new arrives; processing resumes from the stored offsets | Read ACL for `jeopardy-ep-*` groups per topic; TLS CA | MSK owners; `platform-tools lanes acl-request` | Pending ACLs |
| **MSK: `jeopardy.journey-events.v1`** | Canonical events keyed by order (96 partitions, 7 days) | Critical | Processor can't publish, engine can't consume; both resume | Create topic; write ACL for processor and engine (signals), read for engine | `infra/msk/topics.json`; `platform-tools topics` | Pending |
| **MSK: `jeopardy.notifications.v1`** | Live screen updates and Teams alerts (12 partitions, 3 days) | High | Screens stop updating live; alerts wait in the outbox | Create topic; write ACL engine, read ACL console | same | Pending |
| **jeopardy-event-processor** (CF) | Reads every source topic, drops noise, maps with adapters, finds the order, publishes; archives raw payloads | Critical | Events wait in MSK (7-day retention on sources is the OMS teams' setting), nothing lost | `processor_instances`, `processor_memory`, autoscaler policy; Vault `kafka`, `clickhouse`, `event-processor`; lanes (`platform-tools lanes apply`) | `vars/<env>.yml`, `manifest-event-processor.yml`, `autoscaler-event-processor.json` | Ready |
| **jeopardy-engine** (CF) | Applies each event in one MongoDB transaction; SLA timers; fallout routing; outbox; analytics writer; replay worker | Critical | No milestone, breach or fallout is recorded; events wait in Kafka; resumes where it stopped | `engine_instances × engine_consumers ≤ 96`; `ROUTING_DEFAULT_TEAM`; watermark lateness (2 min) and idle timeout (5 min); Vault `kafka`, `clickhouse`, `engine` | `vars/<env>.yml`, `manifest-engine.yml` | Ready (sizing unproven, B3) |
| **MongoDB 6.0** (enterprise replica set, db `jeopardy`) | Current state of every order, its events, timers, fallouts, cases, read model, all configuration, users | Critical | Processing pauses (nothing lost, resumes); console can't load anything | One user per app (section 3.4); schema applied by the apps; backups (B4) | DBA team; `db/mongo/schema.json` | Users and backups pending |
| **jeopardy-console** (CF) | UI and API for users: Overview, Orders, work queues, insights, Studio, admin, replay, Teams alerts, anomaly rules, assistant | High | Users can't see or act; tracking and SLA timers go on; Teams alerts wait in Kafka (3 days) | `console_instances`, `console_route`, `CONSOLE_PUBLIC_URL`, `teams_webhook_hosts`, Azure tenant/client IDs; Vault `console` (session secret, channel key, Azure secret, OpenAI key) | `vars/<env>.yml`, `manifest-console.yml`, `autoscaler-console.json` | Ready (needs B1) |
| **Azure AD** | Sign-in and the three roles | Critical for users | Nobody can sign in | App registration, redirect `https://<console_route>/login/oauth2/code/azure`, app roles Jeopardy.Read/Write/Admin, assign users or groups; client secret in Vault | Identity team; `vars` + Vault `console/azure-client-secret` | **Pending (B1)** |
| **Vault** | All connection settings and secrets; each app logs in with its own AppRole | Critical at start-up | Running apps keep working; an app can't start or restart | KV v2 paths `secret/jeopardy/<env>/{kafka,clickhouse,event-processor,engine,console}`; policies; AppRoles; `jeopardy-<app>-vault` services in CF | `deploy/vault/README.md` | Pending per env |
| **Microsoft Teams** (incoming webhooks) | Where paging alerts and anomaly pages land | High | Each card is retried for about 20 s (1 s, 4 s, 15 s; Retry-After honoured), then recorded as FAILED in the delivery log (Admin → Integrations). A longer Teams outage loses those cards; the breaches and fallouts stay on every screen | Channel webhooks entered in Admin → Integrations (encrypted with the channel key); CF egress to `webhook.office.com` etc. | Console admin; CF egress rules | Pilot channel pending |
| **ClickHouse** (VMs) | History for dashboards (Insights), raw payload archive (180 days) for audit and future re-ingest | Medium | Insights show "unavailable"; tracking, alerts, Orders, work queues unaffected; rows wait in the outbox, archive gaps re-read from Kafka | `db/clickhouse/init.sql` applied (ALTERs first on upgrades); one user; URL and credentials in Vault `clickhouse` | VM owners | Pending |
| **Monitoring** (vendor-neutral; Prometheus/Grafana reference) | Scrapes `/actuator/prometheus` on 8080; alerts per [alerts.md](../operations/alerts.md) | High | Failures go unnoticed until users report them | Scrape config, CF network policy to port 8080, alert rules, dashboard | `deploy/monitoring/` | Tool not chosen |
| **Azure OpenAI** | The assistant (Ask Genie) | Low | The assistant says it is not configured; nothing else is affected | `AZURE_OPENAI_ENDPOINT`, `AZURE_OPENAI_DEPLOYMENT`; key in Vault `console/azure-openai-api-key`. Data in prompts leaves to Azure: confirm with security | Vault, manifest | Optional |
| **Cloud Foundry** | Runs the three apps, rolling deploys, health checks, autoscaling | Critical | Apps down | Space, buildpack (`java_buildpack_offline`), App Autoscaler plugin, routes, network policies | `deploy/cloudfoundry/` | Ready |
| **Workflow configuration** (Workflow Studio → `config_publications`) | Adapters, milestone templates, workflows and SLAs for each order type | Critical | Without a publication nothing can be mapped; a bad one is rejected and the previous one kept | Publish the MVP workflows; check with dry-run | Console → Admin → Workflows | Pending content |
| **Lanes** (`topic_lanes`) | Which source topics are read, SHADOW or LIVE, thread counts, and whether tasks no workflow tracks are stopped (`relevance`: MEASURE, then ENFORCE) | Critical | A topic not listed is not read | `platform-tools lanes apply --file=...`; start SHADOW, switch to LIVE at go-live; after a week of `lanes report`, switch busy lanes to `relevance: ENFORCE` (runbook) | `config/` lanes file | Pending |
| **platform-tools** (CLI) | Schema, topics, lanes, `config publish`, archive backfill, `views rebuild`, `bench` | Low (operations only) | Operators use it by hand | `MONGODB_URI` from Vault for the run only | Run as a CF task or from an ops host | Ready |

## 3. What to configure, component by component

### 3.1 Settings per app (non-secret, in `vars/<env>.yml` → manifest)

| Setting | Processor | Engine | Console | Notes |
|---|---|---|---|---|
| `JEOPARDY_ENV` | ✓ | ✓ | ✓ | `prod`; selects the Vault paths |
| `VAULT_ENABLED`, `VAULT_ADDR` | ✓ | ✓ | ✓ | `true`, `vault_addr` |
| `KAFKA_SECURITY_PROTOCOL` | ✓ | ✓ | ✓ | `SSL` (set in the manifests); hostname verification is always on |
| `MONGODB_DATABASE` | ✓ | ✓ | ✓ | `jeopardy` |
| instances / memory | 3 × 2G (CPU autoscaled) | 3 × 2G (fixed) | 2 × 1536M (autoscaled) | prod vars |
| `ENGINE_CONSUMERS` | | 8 | | instances × consumers ≤ 96 |
| `ROUTING_DEFAULT_TEAM` | | ✓ | ✓ | team for fallouts no rule matches |
| `WATERMARK_ALLOWED_LATENESS`, `WATERMARK_IDLE_TIMEOUT` | | 2m, 5m | | event-time tolerance before SLA timers fire |
| `BUNDLE_REFRESH`, `LANE_REFRESH` | 30s | 30s | | how fast configuration changes apply |
| `ARCHIVE_ENABLED` | true | | | raw payloads to ClickHouse |
| `ANALYTICS_OUTBOX_ENABLED`, `ANALYTICS_WRITER_ENABLED` | | true | | history rows to ClickHouse |
| `CONSOLE_PUBLIC_URL`, route | | | ✓ | `https://<console_route>` |
| `AZURE_AD_TENANT_ID`, `AZURE_AD_CLIENT_ID`, role names | | | ✓ | defaults Jeopardy.Read / Write / Admin |
| `CONSOLE_WEBHOOK_HOSTS` | | | ✓ | hosts Teams cards may be posted to |
| `CONSOLE_COOKIE_SECURE` | | | true | never false outside local |
| `JEOPARDY_AUTH_LOCAL` | | | **false** | the local admin login; must stay off in every shared environment |
| `AZURE_OPENAI_ENDPOINT`, `AZURE_OPENAI_DEPLOYMENT` | | | optional | the assistant |

### 3.2 Secrets per app (Vault KV v2, `secret/jeopardy/<env>/...`)

| Path | Keys | Read by |
|---|---|---|
| `kafka` | `bootstrap-servers`, `truststore-pem` (MSK CA as PEM) | all three |
| `clickhouse` | `url`, `username`, `password` | all three |
| `event-processor` | `mongodb-uri`, `actuator-password` | processor |
| `engine` | `mongodb-uri`, `actuator-password` | engine |
| `console` | `mongodb-uri`, `session-secret` (32+ random chars), `channel-key` (32+ random chars, encrypts Teams webhook URLs), `azure-client-secret`, `azure-openai-api-key` (optional), `actuator-password` | console |

Policies grant `read` on the app's own paths only ([deploy/vault/policies](../../deploy/vault/policies/), checked by
`VaultPoliciesTest`). The console refuses to start with a session secret shorter than 32 characters.

### 3.3 Kafka (MSK)

| Item | Value |
|---|---|
| Topics Jeopardy creates | `jeopardy.journey-events.v1` (96 partitions, 7 days), `jeopardy.notifications.v1` (12 partitions, 3 days); `infra/msk/topics.json`, `platform-tools topics` |
| Consumer groups | processor `jeopardy-ep-<lane>` (one per source topic), engine `jeopardy-engine`, console alerts one shared group; console live updates use **no** group |
| ACLs | processor: read sources, write journey-events; engine: read and write journey-events, write notifications; console: read notifications. `platform-tools lanes acl-request` prints the request |
| TLS | CA PEM from Vault; hostname verification on |

### 3.4 MongoDB

| Item | Value |
|---|---|
| Database | `jeopardy` on the enterprise 6.0 replica set (transactions need a replica set) |
| Users | one per app (`mongodb-uri` in each app's Vault path). Each app applies the schema at start-up, so each needs **`readWrite` and `dbAdmin` on `jeopardy`** (create collections and indexes, set validators). To tighten later: apply the schema with `platform-tools` in the pipeline and give the apps `readWrite` only |
| Schema | `db/mongo/schema.json`, version 10; applied idempotently at start-up (`MongoDB schema v10 applied` in the log) |
| After the first deploy of v9 | `platform-tools views rebuild` once per environment (a second run reports 0) |
| Write concern | majority, read concern snapshot, in every journey transaction |
| Retention (TTL, only on finished documents) | journeys, views, fallouts, cases, incidents 180 days after close; `journey_events` 90 days; `process_registry` 120 days; replay jobs 365 days; alert deliveries, anomalies 90 days; dead letters 30 days after resolved; outbox 3 days after sent; fired timers 7 days; `entity_activity` 30 days after the last activity; `flow_stats` 15 days after its hour. Open documents never expire |
| Backups | point-in-time backups of `jeopardy` (B4). Journey state, configuration and users exist only here |
| Scale-out | next step is sharding by `journeyKey` |

### 3.5 ClickHouse

| Item | Value |
|---|---|
| Schema | `db/clickhouse/init.sql`, idempotent; on upgrades run new `ALTER`s before deploying the apps |
| Tables | `raw_events` (180-day TTL), `milestone_telemetry`, `fallout_events`, hourly and 5-minute aggregates (materialized views) |
| User | one user shared by the three apps (Vault `clickhouse`). Accepted for now; split per app if ClickHouse holds other data |
| Backups | `raw_events` is the only copy of original OMS payloads older than Kafka's retention: back it up if re-ingest beyond 7 days matters. The analytics tables can be rebuilt from MongoDB (replay) |

### 3.6 Console users, Teams and alerting

| Item | Where |
|---|---|
| Roles | Azure AD app roles → READ (see everything, use the assistant), WRITE (move fallouts), ADMIN (Studio, routing, anomaly rules, replay, integrations, users, system health) |
| Teams channels and alert rules | Admin → Integrations; start with one pilot channel, "Send test card" |
| Teams and routing | Admin → Fallout routing |
| Anomaly rules (stuck orders, stalled between steps, breached-open, tracking breaks, custom counts) | Admin → Anomaly rules |

## 4. What has been verified

| Area | Evidence |
|---|---|
| No event lost or applied twice | Offsets committed after durable writes; event id is the `_id` in `journey_events`; version-checked journey save; outbox at-least-once with dedupe downstream. Integration tests against real Kafka and MongoDB 6.0 |
| Event-time SLA timers | Fire only behind the watermark; replay judges SLAs like live (004 tests) |
| End to end | 5-item order with companions, fallouts and an at-risk item, in Chromium: Overview, Orders, order and item pages, History agree |
| Write path cost | 7.4 MongoDB commands per event, guarded by a test (004/FR-051) |
| Search at volume | No collection scans in MongoDB's query plans for any search (005/FR-083) |
| Paging | A Teams card survives a short outage: retried with back-off (005/FR-084) |
| Security basics | CSRF origin check, SameSite cookies, security headers, session secret length check, Vault-only secrets, per-app Vault policies, role checks per endpoint, replay admin-only |
| Test suites | engine-core 56, engine-store 62, event-processor 4, engine-app 13, console 47, platform-tools 45, UI 51; spec trace gate; every fix mutation-checked |

**Not verified yet:** throughput at 10× (B3), MongoDB latency from CF (B2), failure drills (kill an instance, MongoDB
failover, ClickHouse down, MSK broker restart) (B3), sign-in with Azure AD (B1).

## 5. Accepted risks and deferred items

| Risk | Impact | Decision |
|---|---|---|
| Signed in without a role = READ | Anyone in the tenant who can sign in sees order data | Revisit with Azure AD (require app assignment in Azure, or deny without a role) |
| Stored events (History tab) visible to READ users | Order data in event payloads; adapters redact only the `redactPaths` they declare | Revisit with Azure AD; review `redactPaths` per adapter before LIVE |
| Sessions are 12-hour signed tokens, not revocable | A removed admin keeps access until expiry | Revisit with Azure AD |
| MSK TLS without client authentication (if so) | Kafka ACLs can't tell the apps apart; topic write access depends on network controls | Confirm with MSK owners; mTLS or SASL allows per-app ACLs |
| Shared ClickHouse user | Any app could read or write any ClickHouse table | Accepted while ClickHouse holds only Jeopardy data |
| Apps hold `dbAdmin` on `jeopardy` | Broader than needed at runtime | Tighten by moving schema application to the pipeline |
| Assistant sends data to Azure OpenAI | Order details leave the platform | Optional; enable only with security sign-off |
| Dead-letter screen and re-ingest (006b) | Parked events are retried automatically, but fixing a parked event needs an operator with database access | Future scope |
| Large UI and engine files (TrackerView 4.7k lines) | Slower, riskier changes | Split as areas are touched |

## 6. Recovery

| Situation | Recovery |
|---|---|
| An app instance dies | CF restarts it; its partitions and leases move to the others |
| Bad deploy | `cf rollback <app>`; schema changes are additive |
| Bad workflow or adapter published | Publish the fix; replay the affected orders (Admin → Replay: dry-run, review, apply); nobody is re-paged |
| MongoDB failover | Transactions retry; processing pauses and resumes |
| MongoDB data loss | Restore from backup (B4), then rewind the engine's consumer group to the restore time: the journey topic keeps 7 days, and events already applied are skipped by their id |
| ClickHouse loss | Tracking unaffected; analytics rebuilt from MongoDB; raw payloads only from its own backup |

## 7. Sizing (prod vars)

| App | Instances | Memory | Scaling | Basis |
|---|---|---|---|---|
| Event processor | 3 | 2G | CPU autoscaling | ≈40M raw messages/day, peak ≈3,000/s |
| Engine | 3 × 8 consumers = 24 threads | 2G | Fixed; up to 96 threads | ≈2M signal events/day, peak ≈250/s, less on `ENFORCE` lanes (only what a workflow needs); ≈7.4 MongoDB commands per event |
| Console | 2 | 1536M | Autoscaling | Stateless; SSE per open browser |

The 10× load test (B3) confirms or corrects these numbers.
