# Tasks: Journey engine (Phase 3)

**Spec:** [spec.md](./spec.md) · **Plan:** [plan.md](./plan.md)

**Test scope (agreed):** lean. Engine-store and engine-core suites from 002 and 003 are reused unchanged. Five new
integration tests run the real engine (and, for the samples, the real processor) on real Kafka and MongoDB. One unit
test covers the watermark rules. No ClickHouse anywhere in this phase. Items checked by hand or deferred to the spec
007 drills are marked `manual:`.

## Shared code (engine-store)
- [x] T001 `JourneyUnitOfWork.SideEffect`: extra writes inside the event's transaction (002 behaviour unchanged without them)
- [x] T002 `FalloutStore` (engine-owned fields on every update, team only on insert) and `RoutingTable` (rule, template rule, adapter queue, default team)
- [x] T003 `CaseStore`: open, escalate and close `jeopardy_cases`
- [x] T004 `WatermarkStore`: partition reports, pure global computation, monotonic global document
- [x] T005 `OutboxStore`: claim by type, `ANALYTICS` type, unsent counts; `ConfigStore.all()`; `StoreCodec` made public for the relay

## The app (`services/jeopardy-engine/engine-app`, CF app `jeopardy-engine`)
- [x] T010 Module, Spring Boot 3.3, Vault, secured actuator, `EngineRuntime` (Spring-free wiring)
- [x] T011 `JourneyConsumer`: transaction per record, park record failures, rewind and back off on infrastructure failures, commit after the batch, partition watermark reports
- [x] T012 `EngineHandle`, `Publications`: one engine per thread, every publication folded in
- [x] T013 `WatermarkTracker`, `TimerScheduler`
- [x] T014 `OutboxRelay`, `NotificationJson` (Flink format), `SignalEvents`
- [x] T015 `ProcessingRetryWorker`
- [x] T016 `EngineMetrics`, `EngineHealthIndicator`
- [x] T017 `event-processor` and `engine-app` runnable jars renamed `*-exec.jar` (the plain jar is a test dependency of the engine's end-to-end test)

## Operations and local development
- [x] T020 `dev.sh engine` (port 8082), local setup guide, Vault README (`actuator-password` for the engine)
- [x] T021 CI: engine-app in the engine job, test reports for all four modules
- [x] T022 Roadmap: ClickHouse analytics writer moved to 007

## Test catalogue

| ID | Test(s) |
|---|---|
| FR-001 | `EngineSamplesIntegrationTest#samplesReachJourneys` |
| FR-002 | `EngineSamplesIntegrationTest#samplesReachJourneys`, `JourneyEngineIntegrationTest#backlogProducesNoFalseBreach` |
| FR-003 | `JourneyEngineIntegrationTest#backlogProducesNoFalseBreach` (every record applied once, offsets committed); MongoDB outage: manual, drill in spec 007 |
| FR-004 | `JourneyEngineIntegrationTest#badRecordsAreParkedAndRetried` |
| FR-005 | `JourneyEngineIntegrationTest#badRecordsAreParkedAndRetried` |
| FR-006 | `EngineSamplesIntegrationTest#samplesReachJourneys` (bundle from MongoDB publications) |
| FR-010 | `JourneyEngineIntegrationTest#backlogProducesNoFalseBreach` (a watermark document per partition) |
| FR-011 | `WatermarkStoreTest`, `JourneyEngineIntegrationTest#backlogProducesNoFalseBreach` |
| FR-012 | `JourneyEngineIntegrationTest#backlogProducesNoFalseBreach` |
| FR-013 | `JourneyEngineIntegrationTest#backlogProducesNoFalseBreach` (breach recorded with `paged` false, no `opsAlert` sent) |
| FR-020 | `JourneyEngineIntegrationTest#falloutsAreRouted` |
| FR-021 | `JourneyEngineIntegrationTest#falloutsAreRouted` |
| FR-022 | `JourneyEngineIntegrationTest#falloutsAreRouted` (console's team change survives a later event) |
| FR-023 | `JourneyEngineIntegrationTest#backlogProducesNoFalseBreach` |
| FR-030 | `JourneyEngineIntegrationTest#backlogProducesNoFalseBreach` (`ANALYTICS` rows written) |
| FR-031 | `JourneyEngineIntegrationTest#crossOrderSignalReachesTargetJourney` (signal marked SENT) |
| FR-032 | `JourneyEngineIntegrationTest#falloutsAreRouted` (field-for-field UI JSON), `EngineSamplesIntegrationTest#samplesReachJourneys` |
| FR-033 | `JourneyEngineIntegrationTest#crossOrderSignalReachesTargetJourney` |
| FR-040 | manual: `/actuator/prometheus` on the local stack (`jeopardy.engine.*`) |
| FR-041 | manual: `/actuator/health` on the local stack shows MongoDB, Kafka, consumers and watermark |
| FR-042 | manual: same security configuration as the processor (003/FR-032); 401 without credentials on the local stack |
| FR-043 | `EngineSamplesIntegrationTest#samplesReachJourneys` (fresh database, schema applied by the runtime) |
| FR-044 | `NestedTriggerPathsTest#nestedPathMatchesWithoutPayload`, `#pathValidation`, `StudioStoreIntegrationTest#badTriggerPathRefused` |
| FR-045 | `JourneyEngineScenarioTest#earlyCloseEventDoesNotCloseEntityOrCancelTimers` (mutation-checked twice), `SalesOrderScenarioIntegrationTest` (in order, billing lagging, Flowable lagging; mutation-checked) |
| FR-046 | `JourneyEngineScenarioTest#breachOutcomeIsKeptAndIndependentOfArrivalOrder` (mutation-checked), `#breachSurvivesFalloutResolutionAndWatchdog` (mutation-checked), `CaseStoreLateBreachTest` |
| FR-047 | `JourneyEngineScenarioTest#movedBackCompletionWritesNoSecondRowAndClearsALateBreach` (mutation-checked), `AnalyticsRowsTest#breachRowsDescribeTheirOwnMilestone` |
| FR-048 | `JourneyEngineScenarioTest#falloutIsPlacedOnTheMilestoneBeingWaitedOn` (mutation-checked); manual: Chromium 2026-11-30, a fallout in `task_reserve_inventory` (no milestone) shown at the step being waited on, with the reason |
| FR-051 | `WritePathCostIntegrationTest` (commands counted by the driver; mutation-checked: stamping every event, never updating other records, never deleting removed timers) |
| FR-052 | `PublicationsIntegrationTest` (append, hourly edit check, removal), `StoresIntegrationTest#configRegistryIsIncremental` |
| FR-049 | `HealthTest` (mutation-checked; `orderHealth`, missed SLA keeps a running order breached), `JourneyEngineScenarioTest#atRiskSurvivesAFallout` (mutation-checked), `EntityViewHealthIntegrationTest` (mutation-checked; `#missedSlaKeepsTheOrderBreached`) |
| FR-050 | `EngineV2RepositoryTest#journeyEngineRunsLocally` |
| SC-001 | `EngineSamplesIntegrationTest#samplesReachJourneys` |
| SC-002 | `JourneyEngineIntegrationTest#backlogProducesNoFalseBreach` (fails with all 18 in-time journeys breached when timers follow the wall clock: checked by mutation) |
| SC-003 | `JourneyEngineIntegrationTest#crossOrderSignalReachesTargetJourney` |
| SC-004 | `JourneyEngineIntegrationTest#falloutsAreRouted` |
| SC-005 | `JourneyEngineScenarioTest#breachOutcomeIsKeptAndIndependentOfArrivalOrder` |
