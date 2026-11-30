# Quickstart: event processor (spec 003)

## Run it locally

```bash
./scripts/dev.sh up && ./scripts/dev.sh build
./scripts/dev.sh lanes        # publish config/ and apply config/lanes.local.json
./scripts/dev.sh processor    # :8081, actuator user ops / password local
./scripts/dev.sh produce      # synthetic samples to the source topics
```

## Onboard a real topic (no code, no restart)

1. Write the adapter mapping: `config/adapters/<topic>.yaml` (same format as the existing ones: include filter,
   redaction paths, common fields, emit or process-definition rules).
2. Publish it: `platform-tools config publish --dir=config` (refuses a bundle that doesn't fully load).
3. Add a lane in SHADOW mode to your environment's lanes file and apply it:
   `platform-tools lanes apply --file=config/lanes.<env>.json`.
4. Let it run, then `platform-tools lanes report --lane=<id>`: how events resolved, and samples of the ones that
   didn't. Fix the mapping and republish until unresolved is near zero.
5. Switch the lane to `"mode": "LIVE"` and apply again.
6. Before go-live, send the MSK owners `platform-tools lanes acl-request --file=... --principal=...`.

## Operate it

| Question | Where |
|---|---|
| Is a lane running? | `/actuator/lanes` or `/actuator/health` (authenticated) |
| Why didn't an event reach its journey? | `dead_letters`: stage, reason, position; CORRELATION letters retry by themselves for 30 minutes |
| Is the raw archive complete? | `platform-tools archive status`: progress, open gaps, expiry risk |
| Re-archive a time range | `platform-tools archive backfill --topic=T --from=ISO --to=ISO` |
