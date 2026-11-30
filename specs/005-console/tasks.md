# Tasks: Console (Phase 4)

**Spec:** [spec.md](./spec.md) · **Plan:** [plan.md](./plan.md)

**Test scope (agreed):**
- **Batch A:** lean; one console integration test on real MongoDB and Kafka with the real engine in front, plus unit tests for the security pieces. Two old pure-logic tests are reused (`JourneyServiceTest`, `SseHubTest`).
- **Batch B (005b-1):** delivered and tested below. The UX rework (navigation, Attention panel, anomaly detectors) is 005b-2.

## Batch A
- [x] T001 Engine read model: `EntityViewStore` side effect (one flat view per entity, in the event's transaction); `schema.json` v4 (`entity_views`, `users`)
- [x] T002 Engine `fallouts.routedTeam`, so a console move can be cleared back to the routed team
- [x] T003 Module `services/jeopardy-console` (Spring Boot 3.3, Vault, UI bundled from `apps/jeopardy-ui/dist`, runnable `*-exec.jar`)
- [x] T004 Sign-in: Azure AD OIDC, HS256 session cookie, READ/WRITE/ADMIN from app roles (none = READ), same-origin writes, local login only in the `local` profile, `users` and `/admin/users`
- [x] T005 Journeys: Mongo `TrackerRepository` behind the unchanged tracker and journey services; `WorkflowCatalog` from the latest publication; four routes instead of eight
- [x] T006 Fallouts: Mongo work queue, teams, rules (re-route on change), moves in transactions with assignment events
- [x] T007 Live updates: groupless reader of `jeopardy.notifications.v1` → SSE, one `/stream` route
- [x] T008 Teams alerts: shared-group consumer (`opsAlert` only), encrypted webhook URLs, host allowlist, admin routes
- [x] T009 UI: `client.ts` on the new routes, whole UI behind sign-in, Microsoft sign-in button, roles (WRITE moves, ADMIN admin screens), Admin → Users, "coming in the next release" for batch B screens
- [x] T010 `dev.sh console` (:8083), Vite proxy to the console, CI, docs, Vault paths
- [x] T011 `platform-tools views rebuild`

## Batch B (next PR)
- [ ] T020 Workflow Studio on MongoDB drafts, validate, publish, YAML export; CLI publish respects console changes
- [ ] T021 ClickHouse analytics writer (drains `ANALYTICS` outbox rows) and analytics endpoints
- [ ] T022 Incidents and assistant on MongoDB
- [ ] T023 Remove Postgres and `services/jeopardy-api`

## Batch B2
- [x] T040 `anomaly_rules` (defaults seeded, ADMIN edit, audit) and `anomalies` collections; schema v6
- [x] T041 Detectors: stuck in milestone, not started, no workflow, engine lag, dead letters, outbox backlog, source silent, custom count rules
- [x] T042 Scan under a lease; open/update/resolve; Teams card per HIGH rule
- [x] T043 API: `/attention`, `/anomalies[/{id}/acknowledge]`, `/admin/anomaly-rules`
- [x] T044 UI: five-area navigation, Attention panel, Anomaly rules screen, no calls before sign-in
- [x] T045 Tests, local stack check, docs

## Test catalogue

| ID | Test(s) |
|---|---|
| FR-001 | `SessionTokenTest#sessionCookieIsSignedAndExpires`; the Azure AD round trip: manual, needs your tenant's app registration (owner action) |
| FR-002 | `SessionTokenTest#rolesFromAppRoles`, `ConsoleIntegrationTest#rolesAreEnforced` |
| FR-003 | `ConsoleIntegrationTest#rolesAreEnforced` (anonymous 401, cross-site and Origin-less writes 403) |
| FR-004 | `ConsoleIntegrationTest#rolesAreEnforced` (local login refused outside the local profile) |
| FR-005 | `ConsoleIntegrationTest#rolesAreEnforced` (`/admin/users`: ADMIN only, SSO settings without the secret) |
| FR-010 | `ConsoleIntegrationTest#journeysAndFalloutsAreServed`, `EngineSamplesIntegrationTest#samplesReachJourneys` |
| FR-011 | `ConsoleIntegrationTest#journeysAndFalloutsAreServed` |
| FR-012 | `ConsoleIntegrationTest#journeysAndFalloutsAreServed`, `JourneyServiceTest` |
| FR-013 | `ConsoleIntegrationTest#journeysAndFalloutsAreServed` |
| FR-014 | `ConsoleIntegrationTest#journeysAndFalloutsAreServed` |
| FR-020 | `ConsoleIntegrationTest#journeysAndFalloutsAreServed` |
| FR-021 | `ConsoleIntegrationTest#journeysAndFalloutsAreServed` |
| FR-022 | `ConsoleIntegrationTest#rolesAreEnforced` (move by WRITE, survives a later engine update) |
| FR-023 | `ConsoleIntegrationTest#rolesAreEnforced` |
| FR-030 | `ConsoleIntegrationTest#alertsDeliveredOnce`, `SseHubTest`; local stack 2026-11-30: a notification reached a subscribed browser stream |
| FR-031 | `ConsoleIntegrationTest#alertsDeliveredOnce` |
| FR-032 | `WebhookSecurityTest`, `ConsoleIntegrationTest#alertsDeliveredOnce` |
| FR-033 | `ConsoleIntegrationTest#alertsDeliveredOnce` |
| FR-040 | `ConsoleIntegrationTest#journeysAndFalloutsAreServed` (schema applied by the console on a fresh database) |
| FR-041 | manual: local stack 2026-11-30, batch B screens show "coming in the next release" and `/auth/me` lists the features |
| FR-050 | `EngineV2RepositoryTest#consoleRunsLocally` |
| FR-051 | manual: local stack 2026-11-30, `views rebuild` built 7 views from journeys written by the 004 engine |
| FR-060 | `ConsoleIntegrationTest#workflowStudio`, `StudioStoreIntegrationTest` |
| FR-061 | `StudioStoreIntegrationTest` (MongoDB wins, `--force` adds a version), `ConsoleIntegrationTest#workflowStudio`; `config/README.md` and YAML headers |
| FR-062 | `AnalyticsRowsTest` (rows match the ClickHouse columns), `EnginePropertiesBindingTest` (shipped config binds); manual: local stack 2026-11-30, 8 outbox rows written to ClickHouse after a failed attempt kept them |
| FR-063 | `AnalyticsQueryBuilderTest`, `JourneyScopeQueryTest` (reused); manual: dashboards on the local stack |
| FR-064 | `ConsoleIntegrationTest#incidentsAndAssistant` |
| FR-065 | `AssistantServiceTest` (reused), `ConsoleIntegrationTest#incidentsAndAssistant` |
| FR-066 | manual: `services/jeopardy-api`, Postgres compose services, CI job and CF manifests removed; `grep -ri postgres` finds only history notes |
| SC-001 | `ConsoleIntegrationTest#journeysAndFalloutsAreServed` |
| SC-002 | `ConsoleIntegrationTest#rolesAreEnforced` |
| SC-003 | `ConsoleIntegrationTest#alertsDeliveredOnce` |
| FR-070 | `ConsoleIntegrationTest#attentionAndAnomalies` (stuck vs recently breached, not started, no workflow; mutation-checked: no grace period flags the recent one) |
| FR-071 | `ConsoleIntegrationTest#pipelineHealth` (engine lag, dead letters, outbox backlog, silent live lane) |
| FR-072 | `ConsoleIntegrationTest#attentionAndAnomalies` (custom rule, unknown filter field refused, WRITE refused, audit row), `#pipelineHealth` (threshold edit changes severity) |
| FR-073 | `ConsoleIntegrationTest#attentionAndAnomalies` (updated while firing, resolved when cleared, WRITE acknowledges) |
| FR-074 | `ConsoleIntegrationTest#attentionAndAnomalies` (one Teams card for the HIGH rule, none on the next scan) |
| FR-075 | manual: local stack 2026-11-30, five areas in Chromium, Attention panel refreshes, no API call before sign-in (0 errors, was 4), no horizontal scroll at 390 px; `attention.test.ts` (client) |
| FR-076 | `ConsoleIntegrationTest#breachOutcomeViews` (filters, live counts by milestone, team, order type); `slaOutcome.test.ts` (client) |
| FR-077 | `ConsoleIntegrationTest#breachOutcomeViews` (built-in rule pages at HIGH; bad custom filter refused at save) |
| FR-078 | `ConsoleIntegrationTest#attentionAndAnomalies` (no-workflow only on System health; WRITE 403), `#pipelineHealth` (pipeline checks absent for users; WRITE cannot acknowledge a system item; anomaly list ADMIN only) |
| FR-079 | `ConsoleIntegrationTest#overviewTilesCountOrders`; `overview.test.ts`; manual: Chromium 2026-11-30, tiles replace the banner and agree with each other, live update without reload |
| FR-080 | `EtaEstimatorTest` (it caught an unboxing crash on steps not started) |
| FR-081 | `slaOutcome.test.ts` (overdue wording); manual: Chromium 2026-11-30 on a 9-milestone item through breach, fallout, resolution and late completion |
| FR-084 | `WebhookSecurityTest#transientFailuresAreRetried` (local HTTP server: 503 then 429 then 200; 404 not retried; gives up after 4; mutation-checked) |
| FR-085 | `TrackingBreakAlarmsIntegrationTest#silentStepTrigger` (HIGH when gone, WARN at 84%, quiet at 70%; rare, unpublished and normal steps never fire; learning with 2 days; mutation-checked: judging unpublished steps fails it) |
| FR-086 | `TrackingBreakAlarmsIntegrationTest#untrackedShareShift` (50% to 83% warns; a quiet lane is not judged) |
| FR-087 | `TrackingBreakAlarmsIntegrationTest#stalledBetweenSteps` (grouped by step; running, recent, fallout, not-started and closed excluded; mutation-checked: ignoring untracked activity fails it) |
| FR-083 | `SearchUsesIndexesIntegrationTest` (MongoDB query plans: no COLLSCAN for any search; mutation-checked by dropping an index) |
| FR-082 | `ConsoleIntegrationTest#overviewTilesCountOrders` (mutation-checked: worst-of order, stored health, a missed SLA keeps the order breached, the Breached filter returns whole orders); `health.test.ts`; manual: Chromium 2026-11-30, Overview, Orders, order and item pages agree (an order at risk with two items in fallout) |
| SC-005 | `ConsoleIntegrationTest#attentionAndAnomalies`, `#pipelineHealth` |
| SC-006 | `ConsoleIntegrationTest#breachOutcomeViews` |
| SC-004 | manual: local stack 2026-11-30, every UI screen opened in Chromium against the console (none 'coming soon'), every screen's API 200, engine filled ClickHouse from the outbox, dashboards read it; Postgres removed |
