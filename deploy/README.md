# Deployment

Jeopardy Engine v2 ([ADR-016](../docs/architecture/adr-016-jeopardy-engine-v2.md)) runs as three Cloud Foundry apps against AWS MSK, an enterprise MongoDB 6.0 replica set and ClickHouse on VMs. Secrets come from Vault.

| What | Where | Spec |
|---|---|---|
| MongoDB collections and indexes | [`db/mongo/`](../db/mongo/) | 001 |
| Jeopardy MSK topics | [`infra/msk/topics.json`](../infra/msk/topics.json), applied with `platform-tools topics` | 001 |
| Vault paths, policies, CF wiring | [`deploy/vault/`](./vault/) | 001 |
| MongoDB latency benchmark on CF | [`specs/001-platform-foundation/quickstart.md`](../specs/001-platform-foundation/quickstart.md) | 001 |
| CF manifests and autoscaling for `jeopardy-event-processor`, `jeopardy-engine`, `jeopardy-console` | added in spec 007 | 007 |

The Kubernetes packs, Terraform, Valkey and `scripts/deploy.sh` were removed in spec 001. [`cloudfoundry/`](./cloudfoundry/) still holds the v1 API and UI manifests. Spec 007 replaces them with manifests for the three v2 apps.
