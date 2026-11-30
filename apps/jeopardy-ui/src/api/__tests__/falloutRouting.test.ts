import { afterEach, describe, expect, it, vi } from 'vitest';
import { clearFalloutMove, createFalloutRule, moveFallout } from '../client';
import { suggestTeamId } from '../../components/routing/FalloutRoutingView';

function captureFetch(status = 200) {
  const calls: Array<{ url: string; init?: RequestInit }> = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url: string, init?: RequestInit) => {
      calls.push({ url, init });
      return new Response('{}', { status, headers: { 'Content-Type': 'application/json' } });
    }),
  );
  return calls;
}

describe('Fallout routing client', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('moves a fallout through the console move endpoint (spec 005) with the reason in the body', async () => {
    const calls = captureFetch();
    await moveFallout('FLT/1?x', 'PARTNER_OPS', 'Partner outage');
    expect(calls[0].url).toBe('/api/v1/fallouts/FLT%2F1%3Fx/move');
    expect(calls[0].init?.method).toBe('POST');
    expect(calls[0].init?.credentials).toBe('include');
    expect(JSON.parse(String(calls[0].init?.body))).toEqual({ teamId: 'PARTNER_OPS', reason: 'Partner outage' });

    await clearFalloutMove('FLT-1', 'Back to rules');
    expect(calls[1].url).toBe('/api/v1/fallouts/FLT-1/move');
    expect(JSON.parse(String(calls[1].init?.body))).toEqual({ teamId: null, reason: 'Back to rules' });
  });

  it('creates "any error" rules with a null error code (PUT /routing/rules/new)', async () => {
    const calls = captureFetch();
    await createFalloutRule({ templateId: 'TMPL_ESIM_ACTIVATION', errorCode: null, teamId: 'PROVISIONING_OPS' });
    expect(calls[0].url).toBe('/api/v1/routing/rules/new');
    expect(calls[0].init?.method).toBe('PUT');
    expect(JSON.parse(String(calls[0].init?.body)).errorCode).toBeNull();
  });

  it('asks the app to sign in when an ops move is rejected as unauthenticated', async () => {
    captureFetch(401);
    const target = new EventTarget(); // test env is node: stand in for window
    vi.stubGlobal('window', target);
    const seen = vi.fn();
    target.addEventListener('jeopardy:auth-required', seen);
    await expect(moveFallout('FLT-1', 'PARTNER_OPS', 'reason')).rejects.toMatchObject({ status: 401 });
    expect(seen).toHaveBeenCalledTimes(1);
  });

  it('suggests valid team codes from names', () => {
    expect(suggestTeamId('Partner Ops L2')).toBe('PARTNER_OPS_L2');
    expect(suggestTeamId('  eSIM / Network—Ops! ')).toBe('ESIM_NETWORK_OPS');
  });
});
