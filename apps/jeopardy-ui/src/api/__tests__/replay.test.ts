import { afterEach, describe, expect, it, vi } from 'vitest';
import { applyReplayJob, createReplayJob, explainEntity, getReplayDiffs, replayInFlight, replayRequestBody } from '../client';

function captureFetch() {
  const calls: Array<{ url: string; init?: RequestInit }> = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url: string, init?: RequestInit) => {
      calls.push({ url, init });
      return new Response('{}', { status: 200, headers: { 'Content-Type': 'application/json' } });
    }),
  );
  return calls;
}

describe('Replay client (spec 006, batch A)', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('order numbers win over the filter, are de-duplicated, and any separator works', () => {
    expect(replayRequestBody(' ORD-1, ORD-2\nORD-1  ORD-3 ', { orderType: 'SALES' })).toEqual({
      orders: ['ORD-1', 'ORD-2', 'ORD-3'],
    });
  });

  it('sends only filled filter fields, and refuses an empty request', () => {
    expect(replayRequestBody('', { orderType: 'SALES', status: '', breachedOnly: false })).toEqual({
      filter: { orderType: 'SALES' },
    });
    expect(replayRequestBody('', { breachedOnly: true })).toEqual({ filter: { breachedOnly: true } });
    expect(() => replayRequestBody('  ', {})).toThrow(/order numbers or at least one filter/);
  });

  it('creates, reads diffs and applies with encoded ids; apply is a POST', async () => {
    const calls = captureFetch();
    await createReplayJob({ orders: ['ORD-1'] });
    await getReplayDiffs('job/1', false, 50);
    await applyReplayJob('job/1');
    expect(calls[0].url).toBe('/api/v1/replay-jobs');
    expect(JSON.parse(String(calls[0].init?.body))).toEqual({ orders: ['ORD-1'] });
    expect(calls[1].url).toBe('/api/v1/replay-jobs/job%2F1/diffs?changedOnly=false&limit=50');
    expect(calls[2].url).toBe('/api/v1/replay-jobs/job%2F1/apply');
    expect(calls[2].init?.method).toBe('POST');
  });

  it('explains an item inside its own journey (the root of the entity key)', async () => {
    const calls = captureFetch();
    await explainEntity('ORD-9:ITM 1');
    expect(calls[0].url).toBe('/api/v1/journeys/ORD-9/explain?entityKey=ORD-9%3AITM%201');
  });

  it('keeps polling only while the engine still has work to do', () => {
    expect(['DRY_RUN_REQUESTED', 'DRY_RUNNING', 'APPLY_REQUESTED', 'APPLYING'].every((s) => replayInFlight(s as never))).toBe(true);
    expect(['READY', 'APPLIED', 'FAILED'].some((s) => replayInFlight(s as never))).toBe(false);
  });
});
