# Tasks: Console (Phase 4)

**Spec:** [spec.md](./spec.md) · **Plan:** [plan.md](./plan.md)

**Test scope (agreed):**
- **Batch A:** lean; one console integration test on real MongoDB and Kafka with the real engine in front, plus unit tests for the security pieces. Two old pure-logic tests are reused (`JourneyServiceTest`, `SseHubTest`).
- **Batch B:** its requirements are marked `manual: batch B` below until that PR delivers and tests them.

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
| FR-060 | manual: batch B |
| FR-061 | manual: batch B |
| FR-062 | manual: batch B |
| FR-063 | manual: batch B |
| FR-064 | manual: batch B |
| FR-065 | manual: batch B |
| FR-066 | manual: batch B |
| SC-001 | `ConsoleIntegrationTest#journeysAndFalloutsAreServed` |
| SC-002 | `ConsoleIntegrationTest#rolesAreEnforced` |
| SC-003 | `ConsoleIntegrationTest#alertsDeliveredOnce` |
| SC-004 | manual: batch B |
