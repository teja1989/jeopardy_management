# Cloud Foundry deployment (spec 007)

Three apps, deployed separately (ADR-016). The console serves the UI, so there is no separate UI app.

| App | Manifest | Route | Instances (prod) | Scaling |
|---|---|---|---|---|
| `jeopardy-event-processor` | `manifest-event-processor.yml` | internal only (`*.apps.internal`) | 3 | CPU autoscaler, 3 to 12 (`autoscaler-event-processor.json`) |
| `jeopardy-engine` | `manifest-engine.yml` | internal only | 3 × 8 consumer threads | Fixed. Throughput is bounded by the journey topic's 96 partitions, so `engine_instances × engine_consumers ≤ 96` |
| `jeopardy-console` | `manifest-console.yml` | public (`console_route`) + internal | 2 | CPU and response-time autoscaler, 2 to 4 (`autoscaler-console.json`) |

Instance counts are the starting point. Spec 007 batch B confirms them with a load test at 10× (30,000 raw messages/s into the processor).

## What is where

- **Manifests:** shape of each app (memory, health checks, routes, the Vault service it binds, non-secret settings as `((variables))`).
- **`vars/<env>.yml`:** the values of those variables for `dev`, `test` and `prod`. **No secrets**: `push.sh` refuses a vars file with anything that looks like a password, token, key or a URI with credentials. Values marked `CHANGE_ME` (Vault address, console route, Azure AD tenant and client IDs) must be filled in by the platform team; `push.sh` refuses to deploy while one is left.
- **Secrets:** in Vault only (`deploy/vault/README.md`). Each app logs in with its own AppRole, read from its bound user-provided service `jeopardy-<app>-vault`.
- **`push.sh`:** the one command the pipeline runs per app.

## First deploy of a space (once, by an operator)

1. Vault policies, AppRoles and secrets for the environment: `deploy/vault/README.md`.
2. One user-provided service per app holding its AppRole (typed by an operator, never committed):
   ```bash
   for app in event-processor engine console; do
     cf create-user-provided-service jeopardy-$app-vault -p '{"role-id":"...","secret-id":"..."}'
   done
   ```
3. Network policies so the monitoring scraper can reach the internal routes on port 8080 (see `deploy/monitoring/README.md`).
4. MSK topics (`infra/msk/topics.json`), MongoDB users and the ClickHouse schema (`db/clickhouse/init.sql`): see the go-live checklist in `docs/operations/runbook.md`.

## Each deploy (the pipeline)

```bash
deploy/cloudfoundry/push.sh prod event-processor services/jeopardy-engine/event-processor/target/event-processor-0.1.0-SNAPSHOT-exec.jar
deploy/cloudfoundry/push.sh prod engine          services/jeopardy-engine/engine-app/target/engine-app-0.1.0-SNAPSHOT-exec.jar
deploy/cloudfoundry/push.sh prod console         services/jeopardy-console/target/jeopardy-console-0.1.0-SNAPSHOT-exec.jar
```

- **Order:** apply any ClickHouse `ALTER` in `db/clickhouse/init.sql` first, then the event processor, the engine, the console. The engine applies the MongoDB schema itself on start.
- **Rolling:** new instances must pass their readiness check before old ones stop. A failing check stops the rollout, and the old version keeps serving. Roll back with `cf rollback <app>` (or push the previous jar).
- **Dry run:** `DRY_RUN=1 ALLOW_PLACEHOLDERS=1 deploy/cloudfoundry/push.sh prod engine <jar>` prints the cf commands.
- **Autoscaling** policies are attached on every push (App Autoscaler CLI plugin required).

## Settings

| Variable | Meaning |
|---|---|
| `java_buildpack` | Name of the Java buildpack in your foundation (offline variant by default) |
| `java_opts` | Heap at 70% of the container, and exit on out-of-memory so CF restarts the instance |
| `vault_addr` | Vault URL |
| `mongodb_database` | `jeopardy` |
| `routing_default_team` | Team for fallouts no routing rule matches |
| `engine_consumers` | Consumer threads per engine instance |
| `console_route` | Public hostname of the console |
| `teams_webhook_hosts` | Hosts the console may post Teams cards to |
| `azure_tenant_id`, `azure_client_id` | Azure AD app registration for sign-in (the client secret is in Vault) |
