# Implementation Plan: Console (Phase 4)

**Spec:** [spec.md](./spec.md) · **Tasks:** [tasks.md](./tasks.md)

## Shape

```
Azure AD ──OIDC──► jeopardy-console (Spring Boot, React UI bundled, :8083)
                     │ reads: entity_views, journeys, journey_events, fallouts, jeopardy_cases, teams, routing_rules
                     │ writes: users, teams, routing_rules, fallouts.team (+ assignment_events), alert config
                     ├─ groupless consumer  ◄── jeopardy.notifications.v1 ──► SSE fan-out to browsers
                     └─ group jeopardy-console-alerts ◄── (opsAlert only) ──► Teams webhooks, alert_deliveries
jeopardy-engine ── writes entity_views in the event's transaction (new 004 side effect)
```

The console is a new module, `services/jeopardy-console`. Batch A ports from `services/jeopardy-api`:
- **Kept unchanged:** DTOs, the computation in the services (journey view, customer directory, Teams card builder, alert routing rules).
- **Replaced:** the JDBC repositories, now on MongoDB.
- **Merged:** the controllers, into the smaller API below.

The old API stays in the repository, unused, until batch B removes it.

## Read model: `entity_views` (written by the engine)

**Write rule:** one document per entity, `_id` = entity key. It is written by a new `JourneyUnitOfWork` side effect from the entity's state after the event (or timer) is applied, so it can never disagree with the journey.

**Fields:**
- `journeyKey`, `entityKey`, `entityLevel`, `orderFamily`, `orderType`, `itemType`, `parentEntityKey`
- `customerId`, `subscriberId`, `accountType`, `channel`, `region`
- `journeyId`, `journeyRole`, `anchorOrderId`, `blueprintId`, `blueprintVersion`
- `status`, `severity`, `hasActiveFallout`, `attention` (boolean: WARNING/JEOPARDY/BREACHED/IN_FALLOUT, or an active fallout)
- `predictedP50At`, `predictedP90At`, `breachProbability`, `attributes`
- `createdAt`, `lastEventTime`, `updatedAt`, `closedAt`
- `milestones[]`: id, template, name, sequence, status, start/complete/pause, deadlines, error code
- `links[]`: related entity, relationship, coupling
- `errorCodes[]`: error codes of milestones and fallouts, for the error-code filter

**Indexes:**
- `{customerId, createdAt -1}`, `{journeyKey}`, `{createdAt -1}`
- `{attention -1, hasActiveFallout -1, lastEventTime -1}` (default sort)
- `{status, lastEventTime -1}`, `{orderType, createdAt -1}`
- `{"milestones.templateId", "milestones.status"}`, `{errorCodes}`
- TTL on `closedAt`, 180 days (same as journeys)

Prefix search on IDs uses anchored regexes on `_id`, `journeyKey`, `customerId` and `parentEntityKey`, which can use those indexes. Free text falls back to a case-insensitive regex, as `ILIKE` did.

## API map (batch A)

| Endpoint | Role | Replaces |
|---|---|---|
| `GET /auth/login` → Azure AD, `GET /login/oauth2/code/azure` | none | new |
| `POST /auth/login` (local profile only) | none | `/auth/login` |
| `GET /auth/me`, `POST /auth/logout` | none | same |
| `GET /admin/users` | ADMIN | new |
| `GET /journeys` | READ | `/tracker/queue` |
| `GET /journeys/{key}` | READ | `/journeys/{key}`, `/entities/{key}/timeline`, `/orders/{id}/status` |
| `GET /journeys/histogram` | READ | `/tracker/timeline-histogram` |
| `GET /customers/{id}` | READ | `/customers/{id}/orders`, `/customers/{id}/journeys` |
| `GET /workflows` | READ | `/tracker/blueprints` (active workflows from the latest publication) |
| `GET /fallouts` | READ | same |
| `GET /fallouts/{id}` | READ | `/fallouts/{id}/assignment` |
| `POST /fallouts/{id}/move` | WRITE | `POST`/`DELETE /ops/fallouts/{id}/assignment` |
| `GET /teams` | READ | `/fallout-teams` |
| `PUT /teams/{id}` | ADMIN | `POST /teams`, `PUT /teams/{id}` |
| `GET /routing` | ADMIN | `/admin/fallout-routing` |
| `PUT /routing/rules/{id}`, `DELETE /routing/rules/{id}` | ADMIN | `POST`/`PUT`/`DELETE` rules (`new` as id creates) |
| `GET /stream` | READ | 4 stream endpoints (filters: `customerId`, `entityKey`, `opsAlerts`) |
| `GET/PUT/DELETE /alerts/channels[/{id}]` | ADMIN | 3 channel endpoints |
| `GET/PUT/DELETE /alerts/rules[/{id}]` | ADMIN | 3 rule endpoints |
| `GET /alerts/deliveries` | ADMIN | same |
| `POST /alerts/test` | ADMIN | channel test + simulate |

That is 26 routes in batch A. Batch B adds about 14 (studio 6, analytics 5, incidents 3, assistant 2, less the merged ones).

**Dropped (no screen calls them):**
- workflow, adapter and template version lists;
- blueprint status PATCH;
- config seed;
- stream stats;
- the entity and ops-alert streams.

## Sign-in
- **Libraries:** `spring-boot-starter-oauth2-client` with Azure AD as the OIDC provider (`issuer-uri` = `https://login.microsoftonline.com/<tenant>/v2.0`).
- **After login:** the success handler maps the ID token's `roles` to READ/WRITE/ADMIN, upserts `users`, and issues the console's JWT cookie (`jeopardy_session`, HMAC-SHA256, key from Vault).
- **Every request:** authenticated by the cookie (stateless). The OAuth2 login state uses the HTTP session only for the redirect round trip.
- **Role checks:** `@PreAuthorize` per controller method. Same-origin check on POST/PUT/DELETE (Origin or Referer must match the console host), as today's `AdminAuthFilter` did.
- **Local:** the `local` profile plus `JEOPARDY_AUTH_LOCAL=true` enables `POST /auth/login` with a username and password from configuration (default `admin`/`admin123`, role ADMIN). Any other profile refuses it, even when the flag is set.

## Teams webhooks
Channel URLs are encrypted with AES-256-GCM before they are stored:
- key `channel-key` in `secret/jeopardy/<env>/console`;
- random 96-bit nonce per value;
- the channel ID as associated data.

The API returns only `https://…/****` and a `configured` flag. Changing a channel without a new URL keeps the stored one.

## Modules and packages (`services/jeopardy-console`)
- `auth`: security config, OIDC success handler, JWT cookie, local login, `UserStore`, `/auth/*`, `/admin/users`
- `journeys`: `EntityViewRepository` (Mongo), `TrackerService` and `JourneyService` (ported), controller
- `fallouts`: `FalloutQueryRepository`, `RoutingRepository` (Mongo), services (ported), controller
- `stream`: `NotificationFanout` (groupless consumer), `SseHub` (ported), controller
- `alerts`: `AlertStore` (Mongo), `ChannelCrypto`, `AlertRouter` (ported routing service), `AlertConsumer` (shared group), Teams connector and card builder (ported)
- `common`: Mongo and Kafka wiring, error handler, features (`/auth/me` `features`)

## UI changes (`apps/jeopardy-ui`)
- **`api/client.ts`:** same exported functions; URLs and request shapes changed to the new API. Components stay unchanged.
- **Sign-in:** the sign-in screen gets "Sign in with Microsoft", which goes to `/auth/login`. The username form shows only when `/auth/me` says local login is enabled.
- **Admin → Users:** a new tab with the SSO settings and the user list.
- **Batch B tabs:** Dashboards, Studio, Incidents and the assistant show "coming in the next release" when `features` lacks them.
- **Build:** the console's Maven build copies `apps/jeopardy-ui/dist` into `static/` when it exists; `dev.sh console` builds the UI first.

## Testing (lean)
- **`ConsoleIntegrationTest`** (real MongoDB and Kafka):
  - the samples through processor and engine, then queue search, journey view and work queue;
  - roles: READ is denied writes, WRITE moves a fallout, ADMIN only for routing and users;
  - the move survives an engine update.
- **`AlertDeliveryIntegrationTest`:**
  - two console instances: an `opsAlert` produces exactly one delivery to a local HTTP stub;
  - a UI update produces none;
  - the stored webhook is not readable in clear.
- **`AuthTest`** (MockMvc):
  - claims to roles;
  - local login refused outside the local profile;
  - cross-origin write refused.
- **Ported unit tests** that still apply: `JourneyServiceTest`, `SseHubTest`, Teams card and routing parts of `TeamsAlertAndClusteringTest`.
- **UI:** the existing vitest suite, with `client.ts` tests updated to the new URLs.
