-- =============================================================================
-- V3: Milestone Search Covering Indexes on Partitioned `entity_milestones`
--
-- Supports sub-2ms Index-Only Scans and partition-pruned semi-joins for
-- GET /api/v1/tracker/queue?milestone=<template_id|name>&milestoneStatus=<filter>
-- across PostgreSQL 16 monthly range partitions.
--
-- Created on the partitioned parent `entity_milestones`, so PostgreSQL 16
-- automatically propagates all indexes to every existing and future partition.
-- =============================================================================

-- 1. Partial covering index for "orders currently at / stuck on milestone X"
CREATE INDEX IF NOT EXISTS idx_entity_milestones_active_template_entity
    ON entity_milestones (template_id, entity_key, status)
    WHERE status IN ('IN_PROGRESS', 'WARNING', 'JEOPARDY', 'IN_FALLOUT', 'BREACHED', 'PAUSED');

-- 2. Partition-pruned covering index for historical/status-specific milestone search
CREATE INDEX IF NOT EXISTS idx_entity_milestones_template_status_created
    ON entity_milestones (template_id, status, created_at DESC, entity_key);

-- 3. Fast semi-join index when tracked_entities is already narrowed by orderType/status/customerId/q
CREATE INDEX IF NOT EXISTS idx_entity_milestones_entity_template_status
    ON entity_milestones (entity_key, template_id, status);

-- 4. Fast case-insensitive prefix lookup by milestone display name
--    (`LOWER()` returns `text` in PostgreSQL, so `text_pattern_ops` is required.)
CREATE INDEX IF NOT EXISTS idx_entity_milestones_display_lower
    ON entity_milestones (LOWER(display_name) text_pattern_ops, entity_key);
