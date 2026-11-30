import { describe, expect, it } from 'vitest';
import { entityHealth, falloutPlacementText, healthLabel, HEALTH_META, milestoneHealth, worstHealth } from '../health';
import { formatAttainment } from '../../components/overview/OverviewTiles';

describe('005/FR-082 four states everywhere', () => {
  it('a stored health wins; a fallout never is a state', () => {
    expect(milestoneHealth({ health: 'AT_RISK', status: 'IN_FALLOUT' })).toBe('AT_RISK');
    expect(entityHealth({ health: 'ON_TRACK', status: 'IN_FALLOUT' })).toBe('ON_TRACK');
  });

  it('a record stored before health existed maps its status the same way as the engine', () => {
    expect(milestoneHealth({ status: 'COMPLETED' })).toBe('COMPLETED');
    expect(milestoneHealth({ status: 'BREACHED' })).toBe('BREACHED');
    expect(milestoneHealth({ status: 'IN_PROGRESS', slaOutcome: 'BREACHED_OPEN' })).toBe('BREACHED');
    expect(milestoneHealth({ status: 'WARNING' })).toBe('AT_RISK');
    expect(milestoneHealth({ status: 'JEOPARDY' })).toBe('AT_RISK');
    expect(milestoneHealth({ status: 'PAUSED' })).toBe('ON_TRACK');
    expect(milestoneHealth({ status: 'IN_FALLOUT' })).toBe('ON_TRACK');
    expect(milestoneHealth({ status: 'PENDING' })).toBe('NOT_STARTED');
    expect(milestoneHealth({ status: 'CANCELLED' })).toBe('SKIPPED');
    expect(entityHealth({ status: 'CANCELLED' })).toBe('SKIPPED');
  });

  it('only four states are counted; not started is grey and not counted', () => {
    const counted = Object.entries(HEALTH_META).filter(([, m]) => m.counted).map(([k]) => k);
    expect(counted.sort()).toEqual(['AT_RISK', 'BREACHED', 'COMPLETED', 'ON_TRACK']);
    expect(HEALTH_META.NOT_STARTED.label).toBe('Not started');
  });

  it('an order is its worst open record; a late completion keeps Completed with a note', () => {
    expect(worstHealth(['COMPLETED', 'ON_TRACK', 'AT_RISK'])).toBe('AT_RISK');
    expect(worstHealth(['AT_RISK', 'BREACHED', 'NOT_STARTED'])).toBe('BREACHED');
    expect(worstHealth(['COMPLETED', 'COMPLETED'])).toBe('COMPLETED');
    expect(healthLabel('COMPLETED', 'COMPLETED_LATE')).toBe('Completed · late');
    expect(healthLabel('COMPLETED', null)).toBe('Completed');
  });

  it('004/FR-048 explains why a fallout sits on a step it did not fail in', () => {
    expect(falloutPlacementText('TASK_MATCH', 'task_fraud')).toBeNull();
    expect(falloutPlacementText('WAITING', 'task_reserve_inventory')).toContain('“task_reserve_inventory” is not an open milestone');
    expect(falloutPlacementText('ORDER_LEVEL', null)).toContain('shown on the order');
    expect(falloutPlacementText(undefined, 'x')).toBeNull();
  });

  it('SLA attainment shows a dash with nothing completed', () => {
    expect(formatAttainment(null)).toBe('—');
    expect(formatAttainment(97.25)).toBe('97.3%');
  });
});
