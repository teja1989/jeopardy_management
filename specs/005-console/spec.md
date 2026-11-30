# Feature Specification: Console (Phase 4)

**Feature:** `005-console` · **Created:** 2026-11-30 · **Status:** Batch A in review
**Design:** [ADR-016](../../docs/architecture/adr-016-jeopardy-engine-v2.md) · **Constitution:** [v1.0.0](../../.specify/memory/constitution.md) · **Builds on:** [001](../001-platform-foundation/), [002](../002-engine-core-data-model/), [004](../004-journey-engine/)

**Input:**
- Build `jeopardy-console`: the API rewritten on MongoDB, with the React UI bundled.
- Live updates and Teams alerts come from `jeopardy.notifications.v1`.
- Sign-in is Azure AD single sign-on.
- Postgres is removed (batch B).

**Decisions taken before writing (asked and answered):**
- **Two batches, two PRs:**
  - **Batch A (this PR), the operational core:**
    - console app, sign-in and roles;
    - orders and journeys;
    - fallout work queue with teams and routing;
    - live updates;
    - Teams alerts.
  - **Batch B:**
    - Workflow Studio (edit and publish config to MongoDB);
    - ClickHouse analytics writer and the analytics screens;
    - incidents, the assistant, and removal of Postgres and the old API.

  Batch B requirements are listed here and marked as such. They are delivered and tested in the batch B PR.
- **Smaller API.** The 67 endpoints of `jeopardy-api` become about 40. Screens stay the same for users.
  - About 12 endpoints no screen calls are dropped.
  - The tracker's eight Postgres-shaped reads become four, since a journey and its entities live together in MongoDB.
- **Sign-in:**
  - Azure AD single sign-on, with three roles: **READ**, **WRITE** and **ADMIN**.
  - Roles come from Azure AD app roles. A signed-in user without any role gets READ.
  - The local admin login works only in local development.
  - Managing roles in the console's admin settings is a later phase.
  - The admin UI shows the SSO configuration and the users who have signed in.
- **Operators (WRITE) may move a fallout to another team.** Teams and routing rules are ADMIN only.
- **Screens arriving in batch B** (Dashboards, Workflow Studio, Incidents, assistant) show "coming in the next release". No stale data is shown.
- **ClickHouse analytics writer is in batch B** (moved from 007), so dashboards keep working after the switch.
- **Config:**
  - Workflows, adapters, templates and order families are edited and published from the console (batch B).
  - The `config/*.yaml` files in git are the defaults. MongoDB config takes precedence:
    - a CLI publish never overwrites a change made in the console;
    - a note says so in `config/README.md` and in the YAML headers.
  - Admins publish, and every publish is audited.
- **Incidents and the assistant** stay (batch B).

## User scenarios and testing

### User story 1: sign in once with Azure AD and see what my role allows (priority P1)

**Independent test:** sign in as users with each role and call a read, a write and an admin endpoint.

**Acceptance scenarios**
1. **Given** an unauthenticated browser, **when** it opens the console, **then** it is sent to Azure AD. After sign-in it comes back signed in, with a session cookie that is HttpOnly, Secure and SameSite=Lax.
2. **Given** a user with the `Jeopardy.Write` app role, **when** they move a fallout, **then** it succeeds. The same request from a READ user gets 403.
3. **Given** a user with no app role, **when** they sign in, **then** they can view everything and change nothing.
4. **Given** an admin, **when** they open Admin → Users, **then** they see the SSO settings (tenant, client ID, role mapping; never the secret) and every user who signed in: name, e-mail, roles, first and last sign-in.
5. **Given** a production profile, **when** someone posts to the local login, **then** it is refused.

### User story 2: find an order and see where it stands (priority P1)

**Independent test:** process the synthetic samples through the processor and the engine, then use the tracker API.

**Acceptance scenarios**
1. **Given** journeys written by the engine, **when** the tracker queue is searched, **then** it returns one row per entity:
   - by ID prefix, customer, status (including ATTENTION), order type or family, item type, account type, channel, region, fallout, error code, team, milestone and milestone status, journey role, or time range;
   - sorted by attention, newest or oldest;
   - with a total count.
2. **Given** an order, **when** its journey is opened, **then** the response is the journey view the UI shows today:
   - members (items and companions) with their SLA state;
   - what holds the journey;
   - the timeline of milestones, fallouts and cases;
   - the canonical events from `journey_events`.
3. **Given** a customer, **when** their directory is opened, **then** their orders are listed with counts of active orders, orders needing attention, and fallouts.
4. **Given** a time range, **when** the histogram is requested, **then** it buckets orders by hour or day.

### User story 3: work the fallout queue (priority P1)

**Acceptance scenarios**
1. **Given** open fallouts, **when** the work queue is opened, **then** it lists them with filters (team, error code, template, order type, search) and facets, and shows MTTR per team.
2. **Given** a WRITE user, **when** they move a fallout to another active team with a reason, **then**:
   - the fallout's team changes;
   - an assignment event records who, when, from, to and why;
   - later engine updates keep the team (004/FR-022).
3. **Given** a moved fallout, **when** the move is cleared, **then** the fallout returns to its routed team.
4. **Given** an admin, **when** they add, change or delete a routing rule, **then**:
   - open fallouts of that milestone that were not moved by hand are re-routed at once and audited, as today;
   - resolved fallouts never change;
   - the engine routes new fallouts with the rule within 30 seconds (004/FR-021).

### User story 4: live updates and Teams alerts (priority P1)

**Acceptance scenarios**
1. **Given** an open order page, **when** the engine changes that order, **then** the browser receives the update within seconds over SSE. Every console instance reads the topic without a consumer group.
2. **Given** a paging alert (`opsAlert: true`), **when** it arrives, **then** exactly one console instance delivers it (one shared group) to the Teams channels its rules match, with dedupe and quiet hours as today. A UI update with `eventType = JEOPARDY_ALERT` is never delivered to Teams.
3. **Given** a Teams webhook URL entered by an admin, **when** it is stored, **then** it is encrypted with a key from Vault and never returned by the API (masked).

### Edge cases
- **Azure AD unreachable:** sign-in fails with a clear page. Existing sessions keep working until they expire (default 12 hours).
- **A fallout moved to a team that is later deactivated:** it stays with that team, and the work queue flags it.
- **SSE clients disconnect:** they reconnect with back-off; no group offsets exist to leak.
- **Two console instances:** the live update fan-out works on each; Teams delivery happens once (shared group), and dedupe in `alert_deliveries` covers a redelivered alert.

## Requirements

### Functional requirements: batch A

**Sign-in and roles**
- **FR-001:** The console MUST sign users in with Azure AD (OIDC authorization code flow), then issue its own session cookie:
  - a signed JWT, HMAC key from Vault;
  - HttpOnly, Secure outside local, SameSite=Lax;
  - 12 h lifetime.
- **FR-002:** Roles MUST be read from the ID token's `roles` claim:
  - mapping is configurable; defaults `Jeopardy.Read`, `Jeopardy.Write`, `Jeopardy.Admin`;
  - no role means READ;
  - ADMIN implies WRITE, which implies READ.
- **FR-003:** Every API endpoint MUST require a session (except `/auth/**`, health and info). Writes need WRITE or ADMIN as listed in the API map (plan.md). State-changing requests MUST be same-origin (Origin or Referer check).
- **FR-004:** The local username/password login MUST work only with the `local` profile, and only when `JEOPARDY_AUTH_LOCAL=true`.
- **FR-005:** Each sign-in MUST upsert `users`: subject (`oid`), name, e-mail, roles, first and last sign-in, sign-in count. `GET /admin/users` (ADMIN) MUST return them together with the SSO settings, never the client secret.

**Orders and journeys**
- **FR-010:** The engine MUST write `entity_views` in the event's transaction: one flat document per entity, for querying (see plan.md for fields and indexes).
- **FR-011:** `GET /journeys` MUST search the queue with the filters and sorts of today's tracker queue (US2.1), returning today's `QueueSearchResponse`.
- **FR-012:** `GET /journeys/{key}` MUST return today's journey view for any member key:
  - members, SLA state, holds and counts, plus the entity timeline (milestones, fallouts, cases, relationships);
  - canonical events from `journey_events`, replacing the raw ClickHouse events.
- **FR-013:** `GET /customers/{id}` MUST return today's customer order directory.
- **FR-014:** `GET /journeys/histogram` MUST return today's timeline histogram.

**Fallouts**
- **FR-020:** `GET /fallouts` MUST return today's work queue (items, total, facets, MTTR per team) from `fallouts`.
- **FR-021:** `GET /fallouts/{id}` MUST return the fallout's assignment: team, source (RULE, MOVED, ASSIGNED_QUEUE, DEFAULT) and history.
- **FR-022:** `POST /fallouts/{id}/move` (WRITE) MUST:
  - change the team, or clear the move when `teamId` is null, in one transaction with an `assignment_events` entry;
  - only allow active teams;
  - require a reason.
- **FR-023:** `GET /teams`, `PUT /teams/{id}` (ADMIN), `GET /routing`, `PUT /routing/rules/{id}` and `DELETE /routing/rules/{id}` (ADMIN) MUST manage `teams` and `routing_rules`.
  - Every change is attributed to the user.
  - A rule change re-routes open fallouts not moved by hand, with an assignment event each.

**Live updates and alerts**
- **FR-030:** `GET /stream` MUST serve SSE filtered by customer, entity or ops alerts. It is fed by a groupless consumer on `jeopardy.notifications.v1` that starts at the end of the topic.
- **FR-031:** Paging alerts MUST be read by the shared group `jeopardy-console-alerts`. Only `opsAlert: true` messages count. They are routed by `alert_rules` to `notification_channels` with today's dedupe, quiet hours and Adaptive Card, and every outcome is recorded in `alert_deliveries`.
- **FR-032:** Webhook URLs MUST be encrypted at rest (AES-GCM, key from Vault) and never returned by the API.
- **FR-033:** Admin alert endpoints (channels, rules, deliveries, test, simulate) MUST be ADMIN only.

**App**
- **FR-040:** The console MUST serve the built React UI from the same origin, apply the MongoDB schema on start, use Vault for secrets, and expose health (MongoDB, Kafka) and metrics behind authentication.
- **FR-041:** Screens of batch B MUST show "coming in the next release". `/auth/me` returns the enabled features.
- **FR-050:** `dev.sh console` MUST run the console locally (local login enabled) with the UI, documented in the local setup guide.
- **FR-051:** `platform-tools views rebuild` MUST build missing `entity_views` from existing journeys, for journeys written before the read model existed (for example by a 004 engine).

### Functional requirements: batch B1 (backend)
- **FR-060:** Workflow Studio:
  - workflows, adapters, templates and order families are stored as drafts in MongoDB;
  - validate (dry-run);
  - publish (ADMIN) builds and validates the bundle and writes `config_publications` with author, time, change summary and validation result;
  - YAML export.
- **FR-061:** `platform-tools config publish` MUST NOT overwrite items changed in the console unless `--force`. `config/README.md` and the YAML headers say so.
- **FR-062:** A ClickHouse writer MUST drain `ANALYTICS` outbox rows into the existing `milestone_telemetry` and `fallout_events` tables, idempotently.
- **FR-063:** The analytics endpoints and export MUST be ported on ClickHouse with today's responses.
- **FR-064:** Incidents (clustering, acknowledge, resolve) MUST be ported to MongoDB, including alert suppression by an active incident.
- **FR-065:** The assistant MUST be ported with its tools reading MongoDB and ClickHouse.
- **FR-066:** Postgres, `services/jeopardy-api` and their compose services MUST be removed.

### Functional requirements: batch B2 (attention and anomalies)

Goal: every order, item and companion order is tracked, and anything that silently stops is caught.

- **FR-070:** The console MUST detect silently stuck work, judged against the event-time watermark (never the wall clock, so a backlog raises nothing):
  - **Stuck in a milestone:** a milestone in progress whose breach time passed by more than 50% of that step's SLA, with no event for the entity since the breach time.
  - **Not started:** an open order or item with no milestone started 30 minutes after it was first seen.
  - **No workflow:** an order or item tracked for 30 minutes without a matching workflow.
- **FR-071:** The console MUST detect pipeline problems:
  - **Engine lag:** the global watermark behind the wall clock (WARN 5 min, HIGH 15 min).
  - **Dead letters:** new dead letters in the last 15 minutes (WARN 1, HIGH 50).
  - **Outbox backlog:** notification or analytics rows unsent for 10 minutes (WARN 1, HIGH 500).
  - **Source silent:** a LIVE lane with no records for 60 minutes (WARN).
- **FR-072:** Every rule MUST be editable by ADMIN in the console (enabled, thresholds, severity), every change audited. ADMIN MUST be able to add rules: a count of tracked orders or items matching a structured filter (order type, item type, status, severity, milestone, error code, attribute) above WARN/HIGH thresholds. No free-form database queries.
- **FR-073:** Detection MUST run on one console instance at a time (lease), keep one open anomaly per rule listing its subjects (orders, items or lanes, first 50 and the total), update it while it persists and resolve it when it clears. WRITE MAY acknowledge an anomaly.
- **FR-074:** A rule reaching HIGH MUST page Teams once per rule (one card summarising the count and the first subjects), through the existing channels and alert rules, and again only if the rule clears and returns.
- **FR-075:** The UI MUST be organised in five areas: Overview (orders needing action, FR-078), Orders, Work queues (fallouts and incidents), Insights (dashboards and trends), Admin (workflows, integrations, routing, anomaly rules, replay, system health, users). Global search stays at the top. The Attention panel MUST list open anomalies by severity with a link to each subject, refresh without a page reload, and make no API calls before sign-in.
- **FR-076:** The order list MUST filter by SLA outcome: **breached, still open** and **breached, completed late** (004/FR-046), showing per milestone its deadline and how overdue or how late it is. The Attention page MUST show live counts of milestones breached and still open, by milestone, team and order type, with the oldest overdue, read from MongoDB (real time). *(Added 2026-11-30.)*
- **FR-077:** A built-in anomaly rule MUST count milestones breached and still open, per milestone, with WARN and HIGH thresholds editable by ADMIN (FR-072), paging Teams at HIGH once per rule (FR-074). Custom count rules MAY filter on the SLA outcome. *(Added 2026-11-30.)*
- **FR-078:** The users' Overview MUST show only problems with orders (breached and still open, stuck in a milestone, no milestone started, custom order rules), titled "Orders needing action"; the platform and configuration checks (engine behind, source topic silent, dead letters, undelivered outbox rows, no workflow matched) MUST be on an ADMIN-only System health page, and the API MUST refuse them to other roles (listing, and acknowledging a system item). Users see no pipeline status. Detection and Teams paging are unchanged. *(Added 2026-11-30: "attention" was the wrong word for users, and lag is not their concern.)*
- **FR-079:** *(Tile list superseded by FR-082.)* The Overview MUST show its live state as tiles, not a banner: in flight, at risk (warning or jeopardy, never breached), breached and still open, stuck, in fallout and SLA attainment, plus "no milestone started" and custom order rules only when they have a count. Tiles count customer orders with items as the detail line; each opens Orders filtered to exactly what it counts. Breaches are broken down by milestone, team and order type below the tiles. *(Added 2026-11-30: the banner repeated the tiles, "at risk" counted breached orders twice, and "in flight" mixed orders and items.)*
- **FR-080:** An order's or item's estimated completion MUST come from its remaining steps: done steps end when they completed, a running step at its start plus its expected duration (or now, if overdue), a step not started yet after its dependencies; an order's is the latest of itself and its items. *(Added 2026-11-30: it was the ETA of the step that started last, sometimes earlier than the item itself.)*
- **FR-081:** The order and item pages MUST state each fact once and never contradict themselves: the current step once ("Currently on" only when it has started, "Next" otherwise), "Up next" only for the first open step of an open order, a breach shown as breached with how overdue (and as blocked only with an open fallout), a step completed late with how late, the error code on the step and the fallout only, the order's roll-up only on the order page, and no "no SLA" badge. *(Added 2026-11-30.)*
- **FR-082:** Every screen MUST show the four states of 004/FR-049 (On track, At risk, Breached, Completed, with a grey Not started) from one definition, and show a fallout as a separate red badge beside the state, never as a state: on the milestone being waited on (with the failed task and why it is there), on the item, and on the order header. The Overview tiles MUST be On track, At risk, Breached (with milestones and stuck orders as detail), Completed, Fallouts open and SLA attainment; every open order is in exactly one of the first three (its worst record), so they add up to In flight, shown above them with the orders not started. A tile's items are the items of the orders it counts. Completed and SLA attainment (completed orders with no milestone past its deadline) cover the orders placed in the selected period. Orders filters are the same states plus Fallout, and match whole orders by `orderHealth`, so a tile opens exactly the orders it counts. The order header reads "In progress · Step n of m" beside the state, with the reason for At risk or Breached in words (which step, and how late). This replaces FR-079's tile list. *(Added 2026-11-30: "keep it simple: on track, at risk, breached, completed".)*
- **FR-083:** Search MUST stay on indexes at production volume (180 days of orders): order, item, journey, customer, subscriber and fallout identifiers match by prefix, in any case; a word matches the order and item types that contain it (resolved to their exact values first). Counts stop at 10,000 ("10,000+"), and pages stop 10,000 deep (narrow the filters beyond that). Applies to Orders and the fallout work queue. *(Added 2026-11-30 from the code review: unanchored, case-insensitive regexes over unindexed fields and exact counts scanned whole collections.)*
- **FR-084:** A Teams card MUST survive a short outage: network errors, timeouts, HTTP 429 and 5xx are retried with back-off (1 s, 4 s, 15 s; a longer Retry-After is honoured, at most 30 s), then recorded as FAILED in the delivery log. Other 4xx (a wrong or revoked webhook) are not retried. *(Added 2026-11-30 in the production readiness review: a failed card was recorded once and never sent again.)*
- **FR-085:** A built-in system rule ("Workflow step no longer seen") MUST compare, for the start and complete trigger of every step in the newest published configuration, the events that matched it in the last `windowHours` (3) complete hours with the average of the same hours on the earlier `baselineDays` (7) days that have data (003/FR-051). Steps usually seen fewer than `minExpected` (20) times in the window, and steps no longer published, are not judged; with fewer than `minBaselineDays` (3) days of history the rule says it is still learning and never fires. The measure is the largest drop in percent (100: not seen at all): WARN at 80, HIGH (pages) at 100. Each subject names the step, the count and the usual count. *(Added 2026-11-30: a task renamed at the source, or a changed payload, makes a step never start, and nothing else alarms.)*
- **FR-086:** A built-in system rule ("Untracked events changed sharply") MUST compare, per live lane, the share of signal events no workflow tracks in the same windows as FR-085. Lanes with fewer than `minEvents` (200) signal events in the window or usually are not judged. The measure is the largest change in percentage points, either way: WARN at 15, no HIGH by default. *(Added 2026-11-30: the OMS adding or renaming tasks shows here first.)*
- **FR-087:** A built-in order rule ("Orders stalled between steps") MUST find open orders and items with a step completed and a step still to do, none running (in progress, at risk, breached, in fallout or paused), no open fallout, and no event at all, tracked or untracked (003/FR-018), for `afterMinutes` (240) of event time behind the watermark. Subjects are grouped by the last step they completed, largest group first, then the orders. The measure is the largest group: WARN at 5, HIGH at 25. It covers what the stuck rule (a running step past its SLA) and the not-started rule (no step started) cannot: a hand-off between two steps that never happens. *(Added 2026-11-30.)*

### Key entities
- **Entity view:** one per entity, flattened for queries (written by the engine).
- **User:** someone who signed in, with roles from Azure AD.
- **Team, routing rule:** owned by the console; read by the engine.
- **Assignment event:** a move of a fallout between teams.
- **Notification channel, alert rule, alert delivery:** Teams alerting.

## Success criteria
- **SC-001:** The samples, through the processor and the engine, are found by the console's queue search and shown in the journey view, with their fallouts in the work queue.
- **SC-002:** A READ user can view and cannot change anything. A WRITE user can move a fallout. Only an ADMIN can change routing, alert channels and see users.
- **SC-003:** A paging alert produces exactly one Teams delivery across two console instances. A UI update produces none.
- **SC-005 (batch B2):** A stuck order, a not-started order, an order with no workflow and an engine stall are each shown in the Attention panel within two detection cycles, and a HIGH rule pages Teams once.
- **SC-006:** An order with one milestone breached and still open and another breached but completed late appears under the matching order-list filter for each, and in the live counts only for the open one.
- **SC-004 (batch B):** Every screen of today's UI works against the console, and Postgres is gone.

## Assumptions
- **Azure AD app registration:**
  - your team creates it with the three app roles;
  - redirect URI `https://<console host>/login/oauth2/code/azure`;
  - client secret in Vault (`secret/jeopardy/<env>/console`).
- **Sticky sessions:** CF session affinity covers the few seconds of the OIDC login dance. After that the session is a stateless cookie, so any instance serves it.
- **Volume:** `entity_views` is one small document per entity. The work queue reads `fallouts`, which only holds open and recent fallouts within the 180-day TTL.
- **Out of scope:** role management in the console (later phase), replay and dead-letter screens (006), CF manifests (007).
