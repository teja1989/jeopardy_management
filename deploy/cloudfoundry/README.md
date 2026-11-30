# Cloud Foundry

The v2 apps (`jeopardy-event-processor`, `jeopardy-engine`, `jeopardy-console`) get their manifests and autoscaling in
spec 007. The console serves the UI, so there is no separate UI app, and the old Postgres API is gone (spec 005, FR-066).

Connection settings and secrets come from Vault (`secret/jeopardy/<env>/...`, see `deploy/vault/README.md`), never from
manifest variables. `autoscaler-policy.json` is kept as the starting point for 007.
