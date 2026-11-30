# Quickstart: Journey engine (Phase 3)

Local, on the compose stack (see [local setup](../../docs/development/local-setup.md)):

```bash
./scripts/dev.sh up
./scripts/dev.sh lanes                                   # publish config/ and the local lanes
./scripts/dev.sh processor                               # terminal 1, :8081
WATERMARK_IDLE_TIMEOUT=20s ./scripts/dev.sh engine       # terminal 2, :8082 (short idle for a quick local loop)
./scripts/dev.sh produce                                 # terminal 3
```

Check:
- `db.journeys.find()` holds the sample journeys, `db.journey_events.countDocuments()` equals the canonical events published.
- `db.watermarks.find()` has one document per journey-topic partition and a `global|jeopardy.journey-events.v1` document.
- `jeopardy.notifications.v1` carries live updates (`eventType`, `entityKey`, ...) and, for fresh alerts only, `opsAlert: true`.
- `curl -u ops:local localhost:8082/actuator/health` shows consumers RUNNING and the watermark reason.

Routing: insert a team and a rule, wait 30 s, then produce a fallout:

```js
db.teams.insertOne({_id: "PAYMENTS_L3", active: true})
db.routing_rules.insertOne({templateId: "TMPL_PAYMENT_AUTH", errorCode: "PAY_GATEWAY_504", teamId: "PAYMENTS_L3"})
```

Tests: `mvn -B -f pom.xml -pl services/jeopardy-engine/engine-app -am verify` (needs Docker).
