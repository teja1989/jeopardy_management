# Fallout routing (ADR-015)

**Status:** Accepted, 2026-11-28. Builds on ADR-014 (zero-config failure detection).

## Problem

Before this change, a fallout's owner was whatever the event said:

- Flowable's `assignedQueue` variable for Fallout BPMN.
- `<DOMAIN>_OPS`, hard-coded in the Stage 3 engine, for fallouts detected from domain events.

There was no list of teams and no way for an admin to say "eSIM activation fallouts go to Provisioning Ops". Changing ownership meant changing the BPMN or the engine.

## Decision

Teams and routing rules are admin configuration in PostgreSQL (Flyway `V4__fallout_routing.sql`). Ownership is resolved in **one** SQL function, `fallout_effective_team(fallout_id, template_id, error_code, raw_queue)`. Every PostgreSQL reader uses it: the work queue, the order page, the Orders queue filter and the live fallout analytics.

Precedence, highest first:

| # | Source | Set by |
|---|--------|--------|
| 1 | `fallout_assignments` MANUAL | A signed-in admin or operator moves one open fallout, with a reason |
| 1 | `fallout_assignments` FROZEN | System. Keeps a resolved fallout's owner when rules change |
| 2 | Rule: milestone template + error code | Admin |
| 3 | Rule: milestone template, any error | Admin |
| 4 | Queue on the event (Flowable `assignedQueue` / engine `<DOMAIN>_OPS`) | Event |
| 5 | `UNASSIGNED` | n/a |

Rules **override Flowable's queue**, at the product owner's choice: Jeopardy is the source of truth for team mapping.

### Behaviour

- **A rule change moves open fallouts immediately.** All changes take one transaction-scoped advisory lock and run in this order:
  1. Freeze the owner of every resolved fallout on the affected milestones.
  2. Snapshot the owners of open fallouts.
  3. Apply the change.
  4. Diff against the snapshot and write one `RULE_CHANGE` audit event per moved fallout.

  The response reports how many open fallouts moved.
- **History never changes.** Resolved fallouts are frozen before any rule change, so per-team MTTR stays honest.
- **Manual moves beat rules** until someone uses "Return to routing rules". Rules:
  - Allowed on open fallouts only.
  - A reason (3–500 characters) is required.
  - Only active teams can receive a fallout.
  - Every move is audited in `fallout_assignment_events`.
- **Teams** have a code, display name, description and active flag. A team that still owns rules cannot be retired, and a retired team cannot receive rules or moves.
- **Milestone** means a milestone template (`TMPL_*`). One template can back many journey steps; `TMPL_BILLING_SYNC` backs 21. The admin screen lists the step names, read from active blueprints, so the reach of a rule is visible.

### Security

- `/api/v1/admin/fallout-routing/**` is admin only, via the existing `AdminAuthFilter`.
- `/api/v1/ops/fallouts/{id}/assignment` (POST to move, DELETE to clear) requires a **signed-in admin or operator** (`Jeopardy.Operator`), with the same CSRF checks as admin mutations. Until SSO creates operator accounts, only the admin can move fallouts.
- The actor recorded in the audit is the token's user, never a value from the request body.
- Inputs are validated against allow-lists, all SQL values are bound as parameters, and rule milestones must exist in config or in fallout data.

## Not covered yet (follow-up)

- **Flink still stamps `entity_fallouts.assigned_group` from the event.** Teams alert routing and the ClickHouse rollups therefore show the event queue, not the routed team. Next step: publish the rules with the config bundle and resolve them in Stage 3 when a fallout is created.
- Rules by order type or journey step, if one milestone template ever needs different teams per journey.
- "My team" views need a team on the user profile, which comes with SSO.
