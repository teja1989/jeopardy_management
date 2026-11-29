# Quickstart: engine core and data model (spec 002)

## Run it

```bash
./scripts/dev.sh doctor && ./scripts/dev.sh up && ./scripts/dev.sh status
./scripts/dev.sh test        # engine-core in seconds
./scripts/dev.sh test all    # everything, including engine-store against MongoDB 6.0
```

## Use the engine (what specs 004 and 006 will do)

```java
JourneyEngine engine = new JourneyEngine(bundleJson);                 // one per thread
JourneySnapshot snap = new JourneySnapshot();                         // or loaded from MongoDB
EngineResult r = engine.onEvent(snap, canonicalEvent, System.currentTimeMillis());
r.mutations();          // entity / milestone changes
r.signals();            // cross-order signals for other journeys
snap.timers().view();   // the entity's SLA deadlines (event time)
```

## Persist it atomically

```java
MongoDatabase db = client.getDatabase("jeopardy");
new SchemaManager().apply(db);                                         // at startup
ConfigStore config = new ConfigStore(db);
CompiledBlueprintRegistry registry = config.buildRegistry();           // every published version
JourneyUnitOfWork uow = new JourneyUnitOfWork(client, db, new JourneyEngine(config.latest().orElseThrow().bundleJson()), () -> registry);

uow.applyEvent(journeyKey, event, now);        // APPLIED or DUPLICATE; all-or-nothing
for (TimerStore.ClaimedTimer t : new TimerStore(db).claimDue(watermark, now, "engine-1", 60_000, 100)) {
    uow.applyTimer(t, now);                     // breach recorded, timer FIRED, alert in outbox
}
```
