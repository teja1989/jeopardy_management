# Implementation plan: Production readiness (Phase 6)

**Spec:** [spec.md](./spec.md) · **Tasks:** [tasks.md](./tasks.md)

## Batch A: deployment pack, operability

### Cloud Foundry (`deploy/cloudfoundry/`)
- One manifest per app; values from `vars/<env>.yml` (non-secret only). Liveness on `/actuator/health/liveness`,
  readiness on `/actuator/health/readiness`, so a rolling push only shifts traffic to instances that are ready.
- Worker apps (processor, engine) get internal routes only, used for metrics scraping; the console gets its public
  route plus an internal one.
- Engine count is fixed (`instances × consumers ≤ 96`); processor and console have App Autoscaler policies.
- `push.sh` is the single entry point for the platform team's pipeline: validates inputs, refuses secret-looking
  vars and `CHANGE_ME` placeholders, needs the app's Vault service, pushes `--strategy rolling`, attaches the policy.

### Vault on CF
Spring Boot flattens `VCAP_SERVICES` into `vcap.services.<name>.credentials.*` before config data (and the Vault
import) is resolved, so each app falls back to its bound service's `role-id`/`secret-id`. Env vars still win.

### Metrics added to the apps
- MongoDB driver command and connection-pool listeners (Micrometer) on every app's client, through
  `MongoClientFactory` in engine-store (driver types only, no metrics dependency in the library).
- Kafka client metrics on each engine consumer, bound and closed with the consumer.

### Monitoring (`deploy/monitoring/`, `docs/operations/alerts.md`)
Vendor-neutral catalogue; Prometheus rules and a generated Grafana dashboard as the reference. A test checks every
expression against the names the code registers (with Micrometer's suffixes) and the names scraped from a local
run, and every alert's runbook link against the runbook's headings. CI runs `promtool check rules`.

### Users vs admins (005/FR-078)
The users' Overview shows only order problems; pipeline and configuration checks move to Admin → System health,
enforced in the API (separate ADMIN-only endpoint, ADMIN to list anomalies or acknowledge a system item).

## Batch B
Load generator on the 40M/day profile, drills with recorded results, readiness guides sized from them.
