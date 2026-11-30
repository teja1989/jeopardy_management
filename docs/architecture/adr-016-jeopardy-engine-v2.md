# ADR-016: Jeopardy Engine v2 (Spring Boot, MSK, MongoDB)

**Status:** Accepted, 2026-11-29.

**Supersedes:**
- the Flink streaming engine;
- the PostgreSQL operational store;
- Valkey;
- the internal Kafka cluster;
- the Kubernetes and Terraform deployment packs.

**Keeps:**
- the companion journey model (ADR-013);
- zero-config failure detection (ADR-014);
- the routing precedence of ADR-015. Resolution moves from a SQL function to the engine.

**Delivery:** spec-driven, phase by phase. See [`specs/README.md`](../../specs/README.md) and the [constitution](../../.specify/memory/constitution.md).

## Context

Jeopardy watches every customer order and its companion orders as they move through a Flowable-driven OMS. It tracks each milestone against its SLA, raises fallouts to the right team, and must be able to replay any order's history after a fix.

The v1 design ran a Flink job with RocksDB state, PostgreSQL, Valkey and an internal Kafka cluster on Kubernetes. The team is new to Flink, Flink was not in production, and the load is modest:
- about 40k orders/day;
- about **40M raw messages/day** on the source topics, Flowable noise included (about 3,000/s at peak), all read by
  the event processor;
- of which about **2M/day are signal events** the engine applies (around 23/s on average, about 250/s at peak).

*(Volumes confirmed 2026-11-30 for spec 007: the raw figure sizes the event processor and the raw archive, the
signal figure sizes the engine and MongoDB.)*

The goals are:
- a system that scales;
- replays any events on demand;
- is easy to triage;
- has fewer moving parts.

Constraints from the platform owner:
- **Kafka:** source topics are on AWS MSK over TLS (truststore). They carry no message key, and their partition counts vary per topic. Jeopardy has write access to create its own topics.
- **Database:** no managed PostgreSQL at this load. An enterprise MongoDB 6.0 cluster is available, with permission to create collections.
- **Runtime:** apps run on the existing Cloud Foundry foundation, with secrets in Vault. ClickHouse runs on VMs.
- **Apps:** three, deployed separately for easy triage.

## Decision

### Apps

| CF app | Codebase | Job |
|---|---|---|
| `jeopardy-event-processor` | `jeopardy-engine` | Reads every OMS topic through config-driven lanes, archives raw payloads to ClickHouse, finds the journey key, re-keys, parks failures as dead letters |
| `jeopardy-engine` | `jeopardy-engine` | Applies each event to its journey in one MongoDB transaction. Its background work, claimed with leases, covers SLA timers, outbox dispatch, the ClickHouse analytics writer, replay and dead-letter retry. |
| `jeopardy-console` | `jeopardy-console` (today's API) | React UI bundled into the Spring Boot API: REST, live updates, Teams alerts, routing, triage and replay requests |

Both codebases share `engine-core`, a pure-Java library with no I/O. It holds the adapters, workflows, journey state and the ONNX ETA scorer.

### Flow

```mermaid
flowchart LR
  SRC["OMS source topics<br/>MSK · N topics · partitions vary<br/>no message key"] -->|"1 poll (lane per topic)"| EP["jeopardy-event-processor"]
  EP -->|"2 raw payload"| CH[("ClickHouse on VMs<br/>raw_events · analytics")]
  EP <-->|"parent-process lookup · dead letters"| MDB[("MongoDB 6.0<br/>db jeopardy")]
  EP -->|"3 re-key by journey"| JE["jeopardy.journey-events.v1<br/>96 partitions · 7 days"]
  JE -->|"4 ordered per journey"| ENG["jeopardy-engine<br/>+ background: timers, outbox,<br/>analytics, replay"]
  ENG <-->|"5 one transaction per event"| MDB
  ENG -->|"6 analytics rows"| CH
  ENG -->|"7 publish"| NT["jeopardy.notifications.v1<br/>12 partitions · 3 days"]
  NT -->|"8 live updates, alerts"| CON["jeopardy-console<br/>UI + API"]
  CON <--> MDB
  CON --> CH
  CON <-->|"9"| PPL["Operators, admins<br/>Microsoft Teams"]
```

1. **The event processor polls** each OMS topic in its own consumer group (one lane per topic). Lanes are documents in MongoDB `topic_lanes`, re-read every 30 s, so a topic is onboarded without a deploy or restart. Partition counts are read from MSK.
2. **It archives the raw payload,** redacted and full size, in ClickHouse `raw_events`, with topic, partition and offset. The archive is off the journey path (spec 003): when ClickHouse is down, journeys keep flowing, the missed offset ranges are recorded as gaps, and a catch-up worker re-reads exactly those offsets from Kafka (no consumer group) once ClickHouse is back. A manual `archive backfill` uses the same path.
3. **It normalises and re-keys.** It drops noise, maps the event with the topic's adapter and finds the journey key (business key first, then the parent-process lookup; the journey key is the root of the entity key, so a companion order is its own journey, linked by cross-order signals). Events whose parent process isn't known yet are parked and retried automatically for up to 30 minutes. It then publishes a compact canonical event, about 1 KB, keyed by journey key. Source offsets are committed once the publish to the journey topic is acknowledged. The raw batch is handed to the archive without waiting (step 2), so ClickHouse never holds up a journey.
4. **The engine consumes in order.** One journey maps to one partition and one thread.
5. **One MongoDB transaction per event:**
   - insert into `journey_events` (a duplicate `_id` means it was already processed, so skip);
   - apply the workflow;
   - update the journey with a version check;
   - upsert fallouts with their routed team;
   - set or cancel SLA timers;
   - add outbox messages.

   Background work is claimed with leases: due timers (behind the watermark), outbox messages, replays and dead-letter retries.
6. **Analytics rows go to ClickHouse** in batches with deduplication tokens.
7. **Notifications** (live updates and alerts) go to `jeopardy.notifications.v1`.
8. **The console reads them.** Live updates are read without a consumer group, so scaling leaves no orphan groups. Alerts are read through one shared group, so each Teams card is sent once.
9. **Operators and Teams see the result.**

### Replay

Live processing and replay call the same `engine-core` function. A replay:
1. loads a journey's stored canonical events in event-time order;
2. rebuilds its state from empty;
3. judges SLAs in event time;
4. shows a diff;
5. applies only after an admin approves, under a journey lease.

It closes false breaches with an audit trail and never re-pages past breaches. Adapter bugs are fixed by re-ingesting from ClickHouse `raw_events` (180 days), then rebuilding.

### Scaling

| Layer | Limit | Grows with |
|---|---|---|
| Event processor | Sum of source partitions (read from MSK) | Each topic's partition count |
| `journey-events.v1` | 96 partitions, fixed after go-live | Event rate only |
| Engine | 96 threads and MongoDB transaction latency | Event rate, not topic count |
| MongoDB | One replica set's write capacity | Next step: shard by `journeyKey` |

### Data

Which store serves which feature: [data-stores.md](./data-stores.md). MongoDB collections, indexes and retention are defined in [`db/mongo/`](../../db/mongo/). Retention uses TTL indexes on fields that are set only when a document is finished (`closedAt`, `resolvedAt`, `sentAt`), so nothing open ever expires.

## Consequences

**Gains**
- Systems removed: Flink, its checkpoints, RocksDB, Valkey, the internal Kafka cluster, PostgreSQL, and the Kubernetes and Terraform packs.
- State is queryable and fixable.
- Replay is a first-class feature.
- New topics need no deploy.
- The whole stack is the team's existing Spring Boot and Cloud Foundry skills.

**Costs**
- About 3,900 lines of SQL data access in the API are rewritten for MongoDB (spec 005).
- A shared MongoDB brings latency outside our control. Spec 001 measures it before any build.
- Database-enforced rules move into code and collection validators.
- One extra MSK hop for compact canonical events: about 10 GB at 7 days.

**Risk to confirm with the MSK owners:** if MSK accepts TLS without client authentication, Kafka ACLs cannot tell Jeopardy's apps apart. Write access to the Jeopardy topics then depends on network controls. Mutual TLS or SASL would allow per-app ACLs.
