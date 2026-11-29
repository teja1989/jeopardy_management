# Tasks: Engine core and data model (Phase 1)

**Spec:** [spec.md](./spec.md) · **Plan:** [plan.md](./plan.md)

## US1: one engine for live and replay (P1)
- [x] T001 [US1] `services/jeopardy-engine` parent and `engine-core` module; move model, adapter registry, workflow registry, entity state and ETA scorer from Flink (`git mv`, history kept)
- [x] T002 [US1] `EventAdapter`: Stage 1 logic with no framework
- [x] T003 [US1] `JourneyEngine`: Stage 3 method bodies with `TimerService`, `Collector`, `TimerTable`, `JourneySnapshot`, `EngineResult` stand-ins
- [x] T004 [US1] Port the tests: `EventAdapterTest` (Stage 1), `JourneyEngineScenarioTest` (Stage 3, in-memory MiniCluster-equivalent driver), `OnnxEtaPredictorTest`, `JourneyRolesTest`
- [x] T005 [US1] `JourneyEngineContractTest`: timers as data, determinism, supplied clock, purity
- [x] T006 [US1] Remove the ETA scorer's wall-clock fallback (found by the purity review)
- [x] T007 [US1] Mutation checks; close the gap they found (timer cancellation, now FR-006)

## US2: journey state that survives restarts and redelivery (P1)
- [x] T010 [US2] `engine-store` module; `StoreCodec` (field-based; pinned workflow excluded)
- [x] T011 [US2] `CompiledBlueprintRegistry.getExactBlueprintVersion` (no fallback)
- [x] T012 [US2] `JourneyStore`, `EventLog`, `TimerStore`, `OutboxStore`, `DeadLetterStore`, `ProcessRegistryStore`, `ConfigStore`
- [x] T013 [US2] `JourneyUnitOfWork` (duplicate aborts by throwing; version-conflict retry)
- [x] T014 [US2] `StoresIntegrationTest`, `JourneyUnitOfWorkIntegrationTest` on MongoDB 6.0

## US3: schema managed by the apps (P2)
- [x] T020 [US3] `schema.json` v2: validators, `schema_migrations`
- [x] T021 [US3] `SchemaManager`; mongosh script applies and verifies validators
- [x] T022 [US3] `SchemaManagerIntegrationTest`

## US4: run everything locally (P2)
- [x] T030 [US4] `docker-compose.yml`: remove Flink, add MongoDB replica set and `mongo-init`, configurable ClickHouse file limit
- [x] T031 [US4] `scripts/dev.sh` and `scripts/tests/dev_sh_test.py`, `dev_stack_smoke_test.py`
- [x] T032 [US4] `infra/msk/topics.local.json`; `docs/development/local-setup.md`; README "Run it locally"
- [x] T033 [US4] Fixes found by running it: Java version behind `JAVA_TOOL_OPTIONS`; ClickHouse rlimit; platform-tools logging; benchmark counted events after cleanup (spec 001 bug)

## Removal
- [x] T040 Remove `services/jeopardy-flink`, `scripts/run-e2e-test.sh`, the Flink agent skill, the Flink CI job and compose services; update AGENTS.md and the architect skill; add a `jeopardy-engine` skill
- [x] T041 `EngineV2RepositoryTest` keeps it that way

## Polish
- [x] T050 CI: `jeopardy-engine` job, `local-stack-smoke` job, `dev.sh` tests in the traceability job
- [x] T051 `MEMORY.md` handoff row; roadmap status

## Test catalogue

| ID | Test(s) |
|---|---|
| FR-001 | `JourneyEngineContractTest#noFrameworkImports`, `EngineV2RepositoryTest#flinkIsGone` |
| FR-002 | `JourneyEngineContractTest#noClockOrIoInEngine` |
| FR-003 | `JourneyEngineContractTest#deterministic` |
| FR-004 | `EventAdapterTest` (8, incl. `#testPoisonPillMalformedJsonRoutesToParseDlq`, `#invalidBundleKeepsThePreviousOne`) |
| FR-005 | `JourneyEngineScenarioTest` (17), `JourneyEngineContractTest#resultsAreReturnedNotEmitted` |
| FR-006 | `JourneyEngineContractTest#timersAreDataAndCompletionRemovesThem` |
| FR-007 | `JourneyEngineScenarioTest#blueprintVersionPinningProtectsMidFlightEntitiesWhileNewEntitiesUseV2` |
| FR-008 | `JourneyEngineContractTest#pagingDependsOnlyOnSuppliedClock` |
| FR-020 | `SchemaManagerIntegrationTest#appliesOnceThenSkips`, `#conflictingIndexStopsStartup`, `#concurrentStartupsAreSafe` |
| FR-021 | `SchemaManagerIntegrationTest#validatorsRejectMalformedDocuments`, `#validatorDriftIsCorrected` |
| FR-022 | `StoresIntegrationTest#journeyRoundTrip`, `#staleSaveConflicts`, `#unknownWorkflowVersionFails` |
| FR-023 | `StoresIntegrationTest#eventLogDedupesAndOrders` |
| FR-024 | `StoresIntegrationTest#timerSync`, `#timersClaimedOnceBehindWatermark`, `#expiredClaimIsReclaimed`, `JourneyUnitOfWorkIntegrationTest#claimedTimerFires` |
| FR-025 | `StoresIntegrationTest#outboxClaimedOnce` |
| FR-026 | `StoresIntegrationTest#deadLetters` |
| FR-027 | `StoresIntegrationTest#processRegistry` |
| FR-028 | `StoresIntegrationTest#configRegistryKeepsEveryVersion` |
| FR-029 | `JourneyUnitOfWorkIntegrationTest#redeliveryWritesNothing`, `#failureBeforeCommitIsAllOrNothing`, `#concurrentWritersOnOneJourney` |
| FR-040 | `EngineV2RepositoryTest#flinkIsGone` |
| FR-041 | `EngineV2RepositoryTest#localStackMirrorsProduction`, `#localTopicsMirrorMsk` |
| FR-042 | `scripts/tests/dev_sh_test.py` (6) |
| SC-001 | `JourneyEngineScenarioTest`, `EventAdapterTest` |
| SC-002 | `JourneyUnitOfWorkIntegrationTest#storedProcessingMatchesInMemoryEngine` |
| SC-003 | `JourneyUnitOfWorkIntegrationTest#interleavedRedeliveryAcrossJourneys` |
| SC-004 | `scripts/tests/dev_stack_smoke_test.py` (CI job `local-stack-smoke`) |
