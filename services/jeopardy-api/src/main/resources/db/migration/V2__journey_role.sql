-- =============================================================================
-- V2: Customer journey role on tracked entities (ADR-013 analytics split)
--
-- journey_role   CUSTOMER  = the order the customer submitted, and its line items
--                COMPANION = an order the business created for a customer order
--                            (internal promo, trade-in, change order, install)
-- anchor_order_id          = the customer order this entity belongs to
--                            (NULL for a companion whose customer order is not known)
--
-- Classification rule (same as the Flink engine and GET /api/v1/journeys):
--   COMPANION if the entity's workflow has linkedOrderConfig.workflowRole
--   LINKED_COMPANION / CHANGE_SUPPLEMENTAL, or its journey_id (JRN-<parent>) points
--   at a different root order than its own entity_key; otherwise CUSTOMER.
--
-- Reporting rule: order volume / order SLA KPIs count journey_role = 'CUSTOMER';
-- companions are reported separately as companion workload.
-- =============================================================================

ALTER TABLE tracked_entities
    ADD COLUMN IF NOT EXISTS journey_role VARCHAR(16) NOT NULL DEFAULT 'CUSTOMER';
ALTER TABLE tracked_entities
    ADD COLUMN IF NOT EXISTS anchor_order_id VARCHAR(128);

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'tracked_entities_journey_role_chk'
    ) THEN
        ALTER TABLE tracked_entities
            ADD CONSTRAINT tracked_entities_journey_role_chk
            CHECK (journey_role IN ('CUSTOMER', 'COMPANION'));
    END IF;
END $$;

-- Backfill existing rows ------------------------------------------------------
WITH companion_workflows AS (
    SELECT DISTINCT blueprint_id
    FROM config_journey_blueprints
    WHERE is_active = TRUE
      AND definition_jsonb -> 'linkedOrderConfig' ->> 'workflowRole'
          IN ('LINKED_COMPANION', 'CHANGE_SUPPLEMENTAL')
),
classified AS (
    SELECT te.entity_key,
           te.created_at,
           split_part(te.entity_key, ':', 1) AS own_root,
           NULLIF(split_part(regexp_replace(COALESCE(te.journey_id, ''), '^JRN-', ''), ':', 1), '') AS journey_root,
           (te.blueprint_id IN (SELECT blueprint_id FROM companion_workflows)) AS companion_by_config
    FROM tracked_entities te
)
UPDATE tracked_entities te
SET journey_role = CASE
        WHEN c.companion_by_config
          OR (c.journey_root IS NOT NULL AND c.journey_root <> c.own_root) THEN 'COMPANION'
        ELSE 'CUSTOMER'
    END,
    anchor_order_id = CASE
        WHEN c.journey_root IS NOT NULL AND c.journey_root <> c.own_root THEN c.journey_root
        WHEN c.companion_by_config THEN NULL   -- companion whose customer order is not known (yet)
        ELSE c.own_root
    END
FROM classified c
WHERE te.entity_key = c.entity_key
  AND te.created_at = c.created_at;

-- Live-count index for the Overview (open entities by role) ------------------
CREATE INDEX IF NOT EXISTS idx_tracked_entities_open_by_role
    ON tracked_entities (journey_role, order_type, account_type)
    WHERE status IN ('IN_PROGRESS', 'WARNING', 'JEOPARDY', 'IN_FALLOUT', 'BREACHED');

CREATE INDEX IF NOT EXISTS idx_tracked_entities_anchor
    ON tracked_entities (anchor_order_id);
