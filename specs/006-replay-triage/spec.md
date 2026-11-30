# Feature Specification: Replay and triage (Phase 5)

**Feature:** `006-replay-triage` · **Created:** 2026-11-30 · **Status:** Batch A in progress
**Design:** [ADR-016](../../docs/architecture/adr-016-jeopardy-engine-v2.md) (Replay) · **Constitution:** [v1.0.0](../../.specify/memory/constitution.md) · **Builds on:** [002](../002-engine-core-data-model/), [003](../003-event-processor/), [004](../004-journey-engine/), [005](../005-console/)

**Input:** after a wrong SLA rule or workflow is fixed, rebuild the affected journeys from their stored events so false breaches close, with an audit trail and no Teams alerts; explain any order's state; triage dead letters.

**Decisions taken before writing (asked and answered):**
- **Two batches, two PRs.** **A (this PR):** replay from stored events (dry-run, diff, ADMIN apply, audit), the replay screen, the order timeline with the "why" panel. **B:** re-ingest from ClickHouse raw events (adapter fixes, events a lane only read in SHADOW mode) and the dead-letter screen.
- **What to replay:** order numbers, or a filter (order type, workflow, status, breached only, time window), capped per job (default 10,000 journeys).
- **Workflow version:** always the latest published version (the point of a replay is to apply a fix); the diff shows the version change.
- **Who:** anyone signed in can request a dry-run; only ADMIN applies. Dead-letter actions are ADMIN only (batch B).
- **Dashboards show corrected history:** a replay replaces the journey's ClickHouse rows and recomputes the affected hourly figures.

## User scenarios

### Story 1: fix a wrong SLA and close the false breaches (P1)
An SLA was set to 10 minutes instead of 10 hours; hundreds of orders show BREACHED. An admin corrects it in Workflow Studio, publishes, opens Replay, filters "order type SALES_UPGRADE, breached, last 7 days", runs a dry-run, reads "312 journeys, 340 breaches closed, 0 new", and applies.
- **Given** the dry-run, **then** nothing in the live state changes and nothing is sent anywhere.
- **Given** the apply, **then** exactly those breaches are gone from the orders, their open cases are closed as corrected, dashboards stop counting them, and Teams receives nothing.
- **Given** an order receives a live event while being replayed, **then** the event is not lost (the replay of that journey is recomputed with it).

### Story 2: understand why an order is where it is (P1)
An operator opens an order and its timeline: every event in event-time order with what it changed; for each milestone, which event started and completed it, its SLA deadlines and where they came from, and, if it is open or breached, why (waiting for a step, closing held until billing, breached at 14:02 because the deadline was 13:55).

### Story 3 (batch B): re-ingest and dead letters
An adapter mapped a field wrongly; after the fix, an admin re-ingests one lane's raw events for a time window and the affected journeys are rebuilt. An admin sees dead letters grouped by reason and lane, retries or discards them (reason required, audited).

### Edge cases
- A journey older than the stored-event retention (90 days) has incomplete history: it is refused (reported), never rebuilt from a partial log.
- A replay finds new breaches (a rule was tightened): they are recorded and cases opened silently, without paging.
- Two replays of the same journey at once: the journey version check serialises them; the second recomputes.
- A replay job interrupted by a restart resumes from where it stopped.

## Requirements

### Functional requirements: batch A
- **FR-001:** A replay job MUST select journeys by order numbers (up to 500) or by a filter (order type, workflow, entity status, breached only, created between), capped at a configurable maximum (default 10,000). Anyone signed in MAY create a dry-run job.
- **FR-002:** A replay MUST rebuild each journey from its stored canonical events in event-time order, from an empty state, on the latest published workflow version, with the same engine functions as live processing; SLA timers fire in event time (a timer due before the next event fires first; after the last event, timers due up to the current global watermark fire).
- **FR-003:** A dry-run MUST store, per journey, a diff of milestones (status, completion, deadlines, breached or not, workflow version) and a job summary (journeys, breaches closed, breaches added, journeys unchanged, journeys refused), and MUST NOT change live state.
- **FR-004:** Only ADMIN MAY apply a dry-run. Apply MUST rebuild each journey again inside one transaction with the journey's version check (so a concurrent live event is included, never lost), and replace its entity state, timers and entity views.
- **FR-005:** Apply MUST close open jeopardy cases whose breach no longer exists (reason REPLAY_CORRECTED) and record new breaches without paging. Human actions on fallouts (team moves) MUST be kept.
- **FR-006:** A replay MUST never send anything to Teams nor publish alert notifications.
- **FR-007:** Apply MUST replace the journey's rows in ClickHouse `milestone_telemetry` and `fallout_events` with the rebuilt ones and recompute the affected hourly aggregates (hours still receiving live data are recomputed once they settle).
- **FR-008:** Journeys whose history is incomplete (older than the stored-event retention, or an entity with no stored events) MUST be refused and listed, never rebuilt.
- **FR-009:** Every job MUST be audited: requester, approver, selection, workflow version, counts, timestamps; kept one year.
- **FR-010:** Jobs run in the engine (claimed with a lease, resumable); the console creates and approves them.
- **FR-011:** The console MUST offer a Replay screen (create with orders or a filter, dry-run summary, per-journey diff, apply, job history), for ADMIN (FR-016).
- **FR-012:** The order view MUST offer a timeline: the entity's events in event-time order with their effects, and per milestone a "why": start and completion events, SLA deadlines and their source, and the reason it is open, held or breached. *(Amended 2026-11-30: one **History** tab lists every event once, newest first, with its effects in words and its raw payload on demand; it replaces the "Timeline & why" and "Technical Audit" tabs, which listed the same events twice. The per-milestone "why" is a sentence in the Progress step detail, beside its warning and breach times, instead of a second table of the same steps.)*
- **FR-016:** Replay MUST be ADMIN only, every action: creating a dry-run, listing jobs, reading a job or its diffs, applying. The Replay screen is an admin screen. The order History tab (FR-012) is not a replay and stays readable by anyone signed in. *(Added 2026-11-30 by the product owner: "all the replays should be in admin". The AI assistant stays open to every signed-in user, read-only included.)*

### Functional requirements: batch B (next PR)
- **FR-020:** ADMIN MAY re-ingest one lane's raw events from ClickHouse for a time window through the current adapters; the affected journeys are then rebuilt (FR-002..FR-008).
- **FR-021:** Events a lane read only in SHADOW mode MAY be re-ingested the same way after the lane goes LIVE.
- **FR-022:** A dead-letter screen MUST list dead letters grouped by reason and lane; ADMIN retries or discards them (one or a whole group), with a reason, audited.

## Success criteria
- **SC-001 (batch A):** With an SLA set wrongly, then corrected and replayed, exactly the false breaches close, the correct breaches stay, and Teams receives nothing.
- **SC-002 (batch A):** A live event arriving during an apply is applied exactly once and is reflected in the replayed journey.
- **SC-003 (batch B):** After an adapter fix, re-ingesting a window rebuilds the affected journeys with the corrected mapping.

## Assumptions
- Stored canonical events are kept 90 days (`journey_events` TTL); raw events 180 days in ClickHouse.
- Cross-order signals this journey sent to others are not re-sent by a replay; signals it received are stored events and are replayed.
- Out of scope: replaying the event processor's journey-key resolution (batch B re-ingest covers adapter fixes).
