import { afterEach, describe, expect, it, vi } from 'vitest';
import { getOpenBreaches, searchTrackerQueue } from '../client';
import { formatLateBy } from '../../components/TrackerView';

function captureFetch() {
  const calls: string[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url: string) => {
      calls.push(url);
      return new Response('{}', { status: 200, headers: { 'Content-Type': 'application/json' } });
    }),
  );
  return calls;
}

describe('SLA outcome views (005/FR-076)', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('reads the live counts of milestones breached and still open', async () => {
    const calls = captureFetch();
    await getOpenBreaches();
    expect(calls[0]).toBe('/api/v1/breaches/open');
  });

  it('sends an SLA outcome as the milestone status, without needing a milestone', async () => {
    const calls = captureFetch();
    await searchTrackerQueue({ milestoneStatus: 'COMPLETED_LATE' } as never);
    expect(calls[0]).toContain('milestoneStatus=COMPLETED_LATE');
    expect(calls[0]).not.toContain('milestone=');
  });

  it('says how late in words a person reads at a glance', () => {
    expect(formatLateBy(null)).toBe('');
    expect(formatLateBy(20_000)).toBe('1m');
    expect(formatLateBy(5 * 60_000)).toBe('5m');
    expect(formatLateBy(125 * 60_000)).toBe('2h 5m');
    expect(formatLateBy(50 * 3_600_000)).toBe('2d 2h');
  });
});
