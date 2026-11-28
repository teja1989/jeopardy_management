-- =============================================================================
-- V4: Admin-configurable fallout routing (teams, milestone rules, assignments)
--
-- Who owns a fallout is resolved in ONE place, fallout_effective_team(), in this order:
--   1. fallout_assignments row  (MANUAL move by a signed-in user, or FROZEN history of a resolved fallout)
--   2. most specific routing rule: milestone template + error code, then milestone template alone
--   3. the queue carried by the event (Flowable assignedQueue, or the engine's <DOMAIN>_OPS default)
--   4. 'UNASSIGNED'
--
-- Rules are live for open fallouts: changing a rule moves them. Before any rule change the API freezes
-- the current team of resolved fallouts of that milestone into fallout_assignments (source FROZEN), so
-- history and per-team MTTR do not change retroactively.
--
-- Scope note: Flink still stamps entity_fallouts.assigned_group from the event; Teams alerts and the
-- ClickHouse rollups use that raw value until the engine applies these rules too (follow-up).
-- =============================================================================

CREATE TABLE IF NOT EXISTS fallout_teams (
    team_id       VARCHAR(64)   PRIMARY KEY CHECK (team_id ~ '^[A-Z0-9][A-Z0-9_]{1,63}$'),
    display_name  VARCHAR(128)  NOT NULL,
    description   VARCHAR(1000),
    active        BOOLEAN       NOT NULL DEFAULT TRUE,
    created_by    VARCHAR(128)  NOT NULL DEFAULT 'system',
    created_at    TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    updated_by    VARCHAR(128)  NOT NULL DEFAULT 'system',
    updated_at    TIMESTAMPTZ   NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS fallout_routing_rules (
    rule_id      BIGSERIAL     PRIMARY KEY,
    template_id  VARCHAR(128)  NOT NULL,
    error_code   VARCHAR(64),
    team_id      VARCHAR(64)   NOT NULL REFERENCES fallout_teams (team_id),
    created_by   VARCHAR(128)  NOT NULL DEFAULT 'system',
    created_at   TIMESTAMPTZ   NOT NULL DEFAULT NOW(),
    updated_by   VARCHAR(128)  NOT NULL DEFAULT 'system',
    updated_at   TIMESTAMPTZ   NOT NULL DEFAULT NOW()
);

-- One rule per (milestone, error code) and one milestone-wide rule (error code NULL) per milestone.
CREATE UNIQUE INDEX IF NOT EXISTS uq_fallout_routing_rules_scope
    ON fallout_routing_rules (template_id, COALESCE(error_code, ''));

CREATE TABLE IF NOT EXISTS fallout_assignments (
    fallout_id   VARCHAR(128)  PRIMARY KEY,
    -- No FK: FROZEN rows may keep a raw event queue that is not a configured team.
    -- MANUAL rows are validated against active teams by the API.
    team_id      VARCHAR(128)  NOT NULL,
    source       VARCHAR(16)   NOT NULL CHECK (source IN ('MANUAL', 'FROZEN')),
    rule_id      BIGINT,
    reason       VARCHAR(500),
    assigned_by  VARCHAR(128)  NOT NULL,
    assigned_at  TIMESTAMPTZ   NOT NULL DEFAULT NOW()
);

-- Append-only audit of every ownership change (manual moves and rule-driven moves of open fallouts).
CREATE TABLE IF NOT EXISTS fallout_assignment_events (
    event_id     BIGSERIAL     PRIMARY KEY,
    fallout_id   VARCHAR(128)  NOT NULL,
    from_team    VARCHAR(128),
    to_team      VARCHAR(128)  NOT NULL,
    source       VARCHAR(16)   NOT NULL CHECK (source IN ('MANUAL', 'MANUAL_CLEAR', 'RULE_CHANGE')),
    rule_id      BIGINT,
    reason       VARCHAR(500),
    actor        VARCHAR(128)  NOT NULL,
    occurred_at  TIMESTAMPTZ   NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_fallout_assignment_events_fallout
    ON fallout_assignment_events (fallout_id, occurred_at DESC);

CREATE OR REPLACE FUNCTION fallout_effective_team(
        p_fallout_id  VARCHAR,
        p_template_id VARCHAR,
        p_error_code  VARCHAR,
        p_raw_queue   VARCHAR)
    RETURNS VARCHAR
    LANGUAGE sql
    STABLE
AS $$
    SELECT COALESCE(
        (SELECT a.team_id FROM fallout_assignments a WHERE a.fallout_id = p_fallout_id),
        (SELECT r.team_id FROM fallout_routing_rules r
          WHERE r.template_id = p_template_id
            AND (r.error_code = p_error_code OR r.error_code IS NULL)
          ORDER BY (r.error_code IS NULL), r.rule_id
          LIMIT 1),
        NULLIF(BTRIM(p_raw_queue), ''),
        'UNASSIGNED')
$$;

-- How the owner was decided: MANUAL | FROZEN | RULE | EVENT | NONE (same precedence as above).
CREATE OR REPLACE FUNCTION fallout_assignment_source(
        p_fallout_id  VARCHAR,
        p_template_id VARCHAR,
        p_error_code  VARCHAR,
        p_raw_queue   VARCHAR)
    RETURNS VARCHAR
    LANGUAGE sql
    STABLE
AS $$
    SELECT COALESCE(
        (SELECT a.source FROM fallout_assignments a WHERE a.fallout_id = p_fallout_id),
        (SELECT 'RULE' FROM fallout_routing_rules r
          WHERE r.template_id = p_template_id
            AND (r.error_code = p_error_code OR r.error_code IS NULL)
          LIMIT 1),
        CASE WHEN NULLIF(BTRIM(p_raw_queue), '') IS NOT NULL THEN 'EVENT' END,
        'NONE')
$$;
