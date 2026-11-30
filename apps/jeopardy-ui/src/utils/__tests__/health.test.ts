import { describe, expect, it } from 'vitest';
import { codeText, riskCause, entityHealth, falloutPlacementText, healthLabel, HEALTH_META, milestoneHealth, stepWhy, worstHealth } from '../health';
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

describe('stepWhy (the sentence in the step detail)', () => {
  const now = Date.parse('2026-11-30T12:00:00Z');
  it('explains a step that has not started', () => {
    expect(stepWhy(null, 'Payment', false, now)).toBe('Waiting for Payment');
    expect(stepWhy({ status: 'PENDING' }, 'Payment', true, now)).toBe('Waiting for its start event');
  });
  it('says how long is left, and that at risk is not yet breached', () => {
    expect(stepWhy({ status: 'IN_PROGRESS', startedAt: '2026-11-30T10:00:00Z', slaBreachAt: '2026-11-30T15:00:00Z' }, null, true, now))
      .toBe('Within its deadlines; breach deadline in 3h 0m');
    expect(stepWhy({ status: 'WARNING', startedAt: '2026-11-30T10:00:00Z', slaBreachAt: '2026-11-30T12:30:00Z' }, null, true, now))
      .toBe('Passed its warning time; breach deadline in 30m');
  });
  it('a fallout does not change the sentence: the SLA does', () => {
    expect(stepWhy({ status: 'IN_FALLOUT', health: 'ON_TRACK', startedAt: '2026-11-30T10:00:00Z', slaBreachAt: '2026-11-30T15:00:00Z' }, null, true, now))
      .toBe('Within its deadlines; breach deadline in 3h 0m');
  });
  it('says how far past the deadline, or how late it finished', () => {
    expect(stepWhy({ status: 'BREACHED', startedAt: '2026-11-30T01:00:00Z', slaBreachAt: '2026-11-30T10:00:00Z' }, null, true, now))
      .toBe('Past its breach deadline by 2h 0m');
    expect(stepWhy({ status: 'COMPLETED', slaOutcome: 'COMPLETED_LATE', lateByMs: 90 * 60_000, startedAt: 'x' }, null, true, now))
      .toBe('Finished 1h 30m after its breach deadline');
    expect(stepWhy({ status: 'COMPLETED', startedAt: '2026-11-30T10:00:00Z', completedAt: '2026-11-30T10:20:00Z' }, null, true, now))
      .toBe('Finished in 20m, within its deadline');
  });
  it('a paused step keeps its deadlines', () => {
    expect(stepWhy({ status: 'PAUSED', startedAt: '2026-11-30T10:00:00Z' }, null, true, now)).toBe('Paused: its deadlines move when it resumes');
  });
});

describe('codeText', () => {
  it('puts engine codes in words and leaves source error codes alone', () => {
    expect(codeText('POST_FALLOUT_STALL')).toBe('No progress after the fallout was fixed');
    expect(codeText('CARRIER_API_TIMEOUT')).toBe('CARRIER_API_TIMEOUT');
    expect(codeText(null)).toBe('');
  });
});

describe('every state says what it means', () => {
  it('the three SLA states are all in progress', () => {
    expect(HEALTH_META.BREACHED.progress).toBe('In progress');
    expect(HEALTH_META.AT_RISK.progress).toBe('In progress');
    expect(HEALTH_META.ON_TRACK.progress).toBe('In progress');
    expect(HEALTH_META.BREACHED.hint).toMatch(/stays breached until the order completes/);
  });
});

describe('riskCause', () => {
  const now = Date.parse('2026-11-30T12:00:00Z');
  it('a step at risk after its fallout was fixed says so, even with its warning time still ahead', () => {
    expect(riskCause({ lastErrorCode: 'POST_FALLOUT_STALL', slaWarningAt: '2026-12-02T01:31:00Z' }, now))
      .toBe('No progress since its fallout was fixed');
  });
  it('otherwise the deadline that passed', () => {
    expect(riskCause({ slaWarningAt: '2026-11-30T08:00:00Z', slaJeopardyAt: '2026-11-30T11:00:00Z' }, now)).toBe('Passed its jeopardy time');
    expect(riskCause({ slaWarningAt: '2026-11-30T08:00:00Z', slaJeopardyAt: '2026-11-30T13:00:00Z' }, now)).toBe('Passed its warning time');
  });
});
