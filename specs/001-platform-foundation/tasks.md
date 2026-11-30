# Tasks: Platform foundation (Phase 0)

**Spec:** [spec.md](./spec.md) · **Plan:** [plan.md](./plan.md)
`[P]` = can run in parallel with the previous task. `[USn]` = user story. Tests are written with or before the code they prove.

## Setup
- [x] T001 Constitution, roadmap and ADR-016: `.specify/memory/constitution.md`, `specs/README.md`, `docs/architecture/adr-016-jeopardy-engine-v2.md`
- [x] T002 Build aggregator `pom.xml`; shared library `libs/jeopardy-kafka-tls`; tool module `tools/platform-tools`
- [x] T003 Traceability gate `scripts/check-spec-trace.py`

## US1: provision MongoDB the same way everywhere (P1)
- [x] T010 [US1] Tests: `tools/platform-tools/src/test/java/com/jeopardy/platform/schema/MongoSchemaScriptIntegrationTest.java` (real mongosh, real MongoDB 6.0)
- [x] T011 [US1] Schema definition `db/mongo/schema.json` (23 collections, 46 indexes)
- [x] T012 [US1] Apply / verify script `db/mongo/jeopardy-schema.js`

## US2: measure MongoDB transaction latency from Cloud Foundry (P1)
- [x] T020 [US2] Tests: `bench/BenchUnitTest.java`, `bench/MongoLatencyBenchIntegrationTest.java`
- [x] T021 [US2] `BenchConfig`, `LatencyStats`, `BenchReport`
- [x] T022 [US2] `MongoLatencyBench`: transaction shape, pacing, consistency check, stop-early report
- [x] T023 [US2] CF manifest `tools/platform-tools/cf/manifest.yml` and runbook `quickstart.md`
- [x] T024 [US2] Fix found by T020: the run must end on the clock when the server can't keep up (regression test has a 60 s timeout)
- [ ] T025 [US2] **Platform owner:** run the 250/s and 1,000/s benchmarks on CF and record them in `research.md` (SC-003)

## US3: provision Jeopardy's MSK topics (P2)
- [x] T030 [US3] Tests: `topics/TopicProvisionerIntegrationTest.java` (real Kafka), `DeliverablesTest` (definition file)
- [x] T031 [P] [US3] `infra/msk/topics.json`
- [x] T032 [US3] `TopicDefinitions`, `TopicProvisioner`, `PlatformTools topics`
- [ ] T033 [US3] **Platform owner:** dry-run, then apply, against MSK

## US4: load the MSK certificate from Vault on Cloud Foundry (P2)
- [x] T040 [US4] Tests: PEM cases in `libs/jeopardy-kafka-tls/.../KafkaTlsSettingsTest.java`; end-to-end PEM in `services/jeopardy-api/.../KafkaTlsEndToEndTest.java`
- [x] T041 [US4] `SSL_TRUSTSTORE_CERTIFICATES` support in `KafkaTlsSettings`; API switched to the shared library

## US5: least-privilege secrets (P3)
- [x] T050 [US5] Tests: `vault/VaultPoliciesTest.java`, `DeliverablesTest#vaultGuideMatchesPolicies`
- [x] T051 [P] [US5] `deploy/vault/policies/*.hcl`, `deploy/vault/README.md`
- [ ] T052 [US5] **Platform owner:** write the policies, AppRoles and KV entries in Vault

## US6: remove infrastructure the design no longer uses (P3)
- [x] T060 [US6] Test: `RepositoryHygieneTest.java`
- [x] T061 [US6] Remove `deploy/k8s`, `deploy/k8s-overlays`, `deploy/terraform`, `scripts/deploy.sh`, Valkey service; superseded notices on v1 docs; `deploy/README.md`, `README.md`, `AGENTS.md` pointers

## Polish
- [x] T070 CI: `platform-foundation` job (lib + tools tests with Docker), traceability gate; API job builds the shared library first
- [x] T071 `MEMORY.md` handoff row

## Test catalogue

Every requirement maps to the tests that prove it. The traceability gate checks that each ID appears in a test (`001/<ID>` in a test name), or is marked manual here.

| ID | Test(s) |
|---|---|
| FR-001 | `DeliverablesTest#schemaDefinitionIsComplete`, `MongoSchemaScriptIntegrationTest#applyIsCompleteAndIdempotent` |
| FR-002 | `MongoSchemaScriptIntegrationTest#applyIsCompleteAndIdempotent` |
| FR-003 | `MongoSchemaScriptIntegrationTest#ttlOnlyOnCompletionFields` |
| FR-004 | `MongoSchemaScriptIntegrationTest#oneActiveWorkflowPerRoutingKey` |
| FR-005 | `MongoSchemaScriptIntegrationTest#routingRulesUnique` |
| FR-006 | `MongoSchemaScriptIntegrationTest#falloutQueueIndexesArePartialOnOpen` |
| FR-007 | `MongoSchemaScriptIntegrationTest#conflictingIndexStopsApply` |
| FR-008 | `MongoSchemaScriptIntegrationTest#verifyReportsDriftWithoutWriting`, `#verifyOnEmptyDatabaseWritesNothing` |
| FR-010 | `MongoLatencyBenchIntegrationTest#sustainsTheTargetRateAndPasses`, `#benchUsesProductionIndexes` |
| FR-011 | `BenchUnitTest#settingsResolveFlagsThenEnvironmentThenDefaults`, `#rejectsOutOfRange` |
| FR-012 | `BenchUnitTest#percentilesUseNearestRank`, `MongoLatencyBenchIntegrationTest#earlyStopStillReports` |
| FR-013 | `MongoLatencyBenchIntegrationTest#thresholdsFailTheRun`, `BenchUnitTest#exitCodes` |
| FR-014 | `BenchUnitTest#refusesNonBenchDatabase`, `MongoLatencyBenchIntegrationTest#cleanupDropsOnlyTheBenchDatabase` |
| FR-015 | `MongoLatencyBenchIntegrationTest#duplicatesAreSkippedAndStateIsConsistent`, `#consistencyCheckDetectsCorruption` |
| FR-016 | `BenchUnitTest#connectionStringIsNeverPrinted`, `#uriOnlyFromEnvironment` |
| FR-017 | `MongoLatencyBenchIntegrationTest#standaloneServerFailsFast` |
| FR-018 | `DeliverablesTest#cfManifestIsTaskOnlyAndSecretFree` |
| FR-020 | `DeliverablesTest#topicDefinitionsMatchTheDesign`, `#topicDefinitionsAreValidated` |
| FR-021 | `TopicProvisionerIntegrationTest#createThenIdempotentThenDriftReported`, `#partitionsNeverReducedIncreasedOnlyWithFlag`, `#brokerErrorIsAFailure` |
| FR-022 | `TopicProvisionerIntegrationTest#commandLineEndToEnd` |
| FR-023 | `TopicProvisionerIntegrationTest#dryRunChangesNothing` |
| FR-030 | `KafkaTlsSettingsTest#pemTextFromVaultIsAcceptedByTheRealKafkaClient` |
| FR-031 | `KafkaTlsSettingsTest#fileAndPemTogetherAreRejected` |
| FR-032 | `KafkaTlsSettingsTest#pemWithCrlfAndWhitespaceIsAccepted`, `#nonPemTextFailsWithoutEchoingTheValue`, `#privateKeyIsRejected` |
| FR-033 | `KafkaTlsSettingsTest#hostnameVerificationStaysOnWithPem` |
| FR-040 | `VaultPoliciesTest` (3 tests) |
| FR-041 | `DeliverablesTest#vaultGuideMatchesPolicies` |
| FR-050 | `RepositoryHygieneTest` (2 tests) |
| SC-001 | `MongoSchemaScriptIntegrationTest#applyIsCompleteAndIdempotent` |
| SC-002 | `MongoLatencyBenchIntegrationTest#sustainsTheTargetRateAndPasses` |
| SC-003 | manual: platform owner runs the benchmark on CF (T025); the tool is covered by SC-002 |
| SC-004 | `TopicProvisionerIntegrationTest#createThenIdempotentThenDriftReported` |
| SC-005 | `libs/jeopardy-kafka-tls` `KafkaTlsEndToEndTest#pemTextOnly` (real TLS-only broker; moved from the removed API in 005) |
| SC-006 | `RepositoryHygieneTest#legacyInfrastructureIsGone` |
