# Research: Event processor (spec 003)

## Decisions

| Topic | Decision | Why | Rejected |
|---|---|---|---|
| Lane config | MongoDB `topic_lanes`, re-read every 30 s, applied by CLI from a file in git | No restart to onboard a topic; no Config Server to run | CF environment (restart per change); Spring Cloud Config Server (another system) |
| Consumer loop | Plain `KafkaConsumer` per thread | The commit rule and rewind are explicit and testable | Spring Kafka listener containers (commit behaviour spread across settings) |
| Archive coupling | One consumer group; archive off the journey path; gaps derived from progress, re-read by offset | ClickHouse can't slow or stop journeys; nothing to log on failure; no second group or ACL | Two groups per topic (double reads); archive inside the commit (ClickHouse outage stops journeys) |
| Journey key | Root of the entity key | Same entity, same key, on every topic, with no lookup | Customer order from the journey id: payloads that carry the id and those that don't would split one entity across two journeys |
| Out-of-order parents | Park in `dead_letters` and retry on a schedule | Survives restarts; doesn't block the partition | Flink's 15 s in-memory buffer |
| Unparseable records | Position, size and SHA-256 only | Can't be redacted, so never copied | Storing the first bytes |

## Findings while building

- **Companion orders can't share their customer order's journey document safely.** Spec 002's plan said all entities of a customer order, companion orders included, live in one journey document. But a trade-in's events on the fulfilment topic carry only the trade-in id, so they can't be placed under the customer order without a lookup that may not have happened yet. Keying by the entity's own root keeps each entity on one journey; companion orders are linked by cross-order signals, as in Flink. Spec 004 routes those signals.
- **The adapter normalises `entityLevel`** to ORDER or ORDER_ITEM; trade-in and promo levels are in `semanticLevel`. The golden files say so.
- **Local ClickHouse ran out of memory** on a 4-core host: ClickHouse 24.8 idles around 450 MB, above the 320 MB local cap, so inserts and the init script's backfills failed. Raised to 1 GB locally. The processor behaved as designed while it failed: journeys flowed, and the archive refilled itself afterwards.
- **The ClickHouse init script runs only on a new volume,** so existing installs need the `ALTER`s at the end of the `raw_events` section. On the VMs, the DBA applies them.
- **Spring Boot's dependency management pins an older Testcontainers** that can't talk to Docker 29; the module imports the Testcontainers BOM first.
