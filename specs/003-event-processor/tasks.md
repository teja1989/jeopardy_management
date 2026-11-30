# Tasks: Event processor (Phase 2)

**Spec:** [spec.md](./spec.md) · **Plan:** [plan.md](./plan.md)

**Test scope (agreed during the phase):** core path tested on real Kafka and MongoDB; store logic tested on real MongoDB.
The ClickHouse archive, kill and outage drills were checked by hand on the local stack and are scheduled as automated
drills in spec 007. They are marked `manual:` below.

## Shared code (engine-core, engine-store)
- [x] T001 `JourneyKeys` (root of the entity key), `EventIds` (deterministic ids), `CanonicalEventCodec` (wire format)
- [x] T002 `ProcessRegistryStore`: entity fields, batched registration, parent walk (depth 6, cycle-safe)
- [x] T003 `DeadLetterStore`: payload and details, batched parking that never revives resolved letters, leased claims per stage, reschedule
- [x] T004 `TopicLaneStore`, `LaneDefinition` (validation, revisions, history), `LaneStatsStore`
- [x] T005 `ArchiveProgressStore`: progress per partition, derived gaps, trailing gaps, leased gap claims
- [x] T006 `ConfigBundleBuilder`: `config/` YAML to a validated bundle
- [x] T007 `schema.json` v3: `topic_lanes`, `topic_lanes_history`, `lane_stats`, `archive_progress`, `archive_gaps`

## US1-US3: the app
- [x] T010 `event-processor` module (Spring Boot 3.3, Vault, actuator, security)
- [x] T011 `LaneManager`, `LaneWorker` (commit rule, rewind and back-off), `KafkaSupport`
- [x] T012 `BatchProcessor`, `JourneyKeyResolver`, `KafkaCanonicalPublisher`, `BundleHolder`
- [x] T013 `CorrelationRetryWorker` (replaces Flink's 15 s in-memory buffer)
- [x] T014 Synthetic samples with golden events (`samples/oms`)

## US4: raw archive
- [x] T020 `RawArchiveWriter` (bounded queue, cool-down, progress), `ClickHouseRawEvents` (HTTP, dedup tokens)
- [x] T021 `ArchiveCatchUpWorker` (trailing gaps, group-less re-read, expiry accounting)
- [x] T022 `raw_events`: lane and source position columns, dedup window, `ALTER`s for existing installs

## Operations and local development
- [x] T030 `platform-tools lanes apply|list|report|acl-request`, `config publish`, `archive status|backfill`
- [x] T031 `config/lanes.local.json`; `dev.sh lanes|processor|produce`; local setup guide; README
- [x] T032 Local ClickHouse memory raised to 1 GB (inserts and init backfills failed at 512 MB)
- [x] T033 CI: event-processor in the engine job

## Test catalogue

| ID | Test(s) |
|---|---|
| FR-001 | `EventProcessorStoresIntegrationTest#laneValidation`, `#laneTopicUniqueAndValidated` |
| FR-002 | `LanesAndCorrelationIntegrationTest#lanesChangeAtRuntime` |
| FR-003 | `LanesAndCorrelationIntegrationTest#lanesChangeAtRuntime` |
| FR-004 | `EventProcessorStoresIntegrationTest#laneApplyAndHistory` |
| FR-005 | manual: shadow lane (`billing` in `lanes.local.json`) runs locally; automated drill in spec 007 |
| FR-006 | `EventProcessorStoresIntegrationTest#laneStats` |
| FR-010 | `SamplesIntegrationTest#samplesMatchGoldenFiles` |
| FR-011 | `EventIdsTest`, `SamplesIntegrationTest#samplesMatchGoldenFiles` |
| FR-012 | `JourneyKeysTest`, `SamplesIntegrationTest#samplesMatchGoldenFiles` |
| FR-013 | `EventProcessorStoresIntegrationTest#registryWalk`, `#registryCycle`, `#registerAllNeverErases`, `SamplesIntegrationTest` |
| FR-014 | `LanesAndCorrelationIntegrationTest#childBeforeParentResolvesAutomatically`, `EventProcessorStoresIntegrationTest#correlationLetterLifecycle`, `#reparkKeepsResolved` |
| FR-015 | `CanonicalEventCodecTest`, `SamplesIntegrationTest#samplesMatchGoldenFiles` |
| FR-016 | `SamplesIntegrationTest#samplesMatchGoldenFiles` (each event exactly once on a clean run); crash redelivery is SC-003 |
| FR-017 | `SamplesIntegrationTest#samplesMatchGoldenFiles`, `EventProcessorStoresIntegrationTest#parkedWithoutOptionalFields` |
| FR-018 | `RelevanceIntegrationTest#enforceSendsOnlyWhatWorkflowsNeed` (activity recorded; mutation-checked), `ConsoleIntegrationTest#attentionAndAnomalies` (ANOM-BUSY not stuck; mutation-checked) |
| FR-019 | `RelevanceTest` (each rule; mutation-checked), `RelevanceEquivalenceTest` (the 5-item scenario plus an untracked task beside every task: 65 of 195 events dropped, every entity ends identical), `RelevanceIntegrationTest` (ENFORCE and MEASURE on real Kafka and MongoDB), `LanesReportIntegrationTest` (the measurement shown to operators) |
| FR-051 | `RelevanceTest#stepsMatched` (each step's start and complete trigger; a fail trigger counts no step), `RelevanceIntegrationTest#enforceSendsOnlyWhatWorkflowsNeed` (`flow_stats` per step and per lane on real Kafka and MongoDB), `MongoSchemaScriptIntegrationTest` (15-day TTL) |
| FR-020 | manual: local stack 2026-11-30, ClickHouse rejecting writes, journeys published normally |
| FR-021 | manual: local stack 2026-11-30, rows redacted, source position set, parse error without payload |
| FR-022 | `EventProcessorStoresIntegrationTest#gapsAreDerivedFromProgress`, `#failuresBeforeFirstWrite`, `#trailingGap` |
| FR-023 | `EventProcessorStoresIntegrationTest#gapClaims`, `#expiredAndReleased` |
| FR-024 | manual: dedup token on every insert (code review); verified with ClickHouse in spec 007 |
| FR-030 | manual: `/actuator/prometheus` on the local stack |
| FR-031 | manual: `/actuator/health` shows MongoDB, Kafka, ClickHouse and every lane on the local stack |
| FR-032 | manual: local stack, `/actuator/prometheus` 401 without credentials, health details only when authenticated |
| FR-033 | `SamplesIntegrationTest#samplesMatchGoldenFiles` (fresh database, schema applied by the runtime) |
| FR-040 | manual: `dev.sh lanes` (lanes apply) on the local stack |
| FR-041 | `ConfigBundleBuilderTest` |
| FR-042 | manual: `archive status` and `archive backfill` not yet run against a real stack; spec 007 drill |
| FR-043 | `NestedTriggerPathsTest` (engine-core: per-item values, PII marker, no payload on the topic; mutation-checked), `DryRunTriggerParityTest` (console) |
| FR-044 | `ShippedOrderAdapterTest` (real config: ORDER_COMPLETED reaches the order and items, not the trade-ins; ORDER_CANCELLED still does) |
| FR-050 | `EngineV2RepositoryTest#eventProcessorRunsLocally` |
| SC-001 | `SamplesIntegrationTest#samplesMatchGoldenFiles` |
| SC-002 | `LanesAndCorrelationIntegrationTest#lanesChangeAtRuntime` |
| SC-003 | manual: kill-mid-batch drill in spec 007; the commit rule is in `LaneWorker` and ids are deterministic (`EventIdsTest`) |
| SC-004 | manual: local stack 2026-11-30, 7 records missed during ClickHouse failures re-archived by trailing gaps without manual action |
| SC-005 | `LanesAndCorrelationIntegrationTest#childBeforeParentResolvesAutomatically` |
| SC-006 | manual: shadow drill in spec 007 |
