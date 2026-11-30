import { afterEach, describe, expect, it, vi } from 'vitest';
import { acknowledgeAnomaly, getAttention, getSystemHealth, saveAnomalyRule } from '../client';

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

describe('Attention client (spec 005, batch B2)', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('reads the Attention panel and acknowledges with an encoded id', async () => {
    const calls = captureFetch();
    await getAttention();
    await acknowledgeAnomaly('stuck-in-milestone:123/x');
    expect(calls[0].url).toBe('/api/v1/attention');
    expect(calls[1].url).toBe('/api/v1/anomalies/stuck-in-milestone%3A123%2Fx/acknowledge');
    expect(calls[1].init?.method).toBe('POST');
  });

  it('reads admin System health from its own endpoint, never mixed into the users\' Overview (005/FR-078)', async () => {
    const calls = captureFetch();
    await getSystemHealth();
    await getAttention();
    expect(calls[0].url).toBe('/api/v1/system-health');
    expect(calls[1].url).toBe('/api/v1/attention');
  });

  it('saves a rule with only its editable fields (never builtIn or updatedBy)', async () => {
    const calls = captureFetch();
    await saveAnomalyRule({
      ruleId: 'port-ins',
      kind: 'CUSTOM_COUNT',
      name: 'Port-ins waiting',
      enabled: true,
      warnAt: 1,
      highAt: 10,
      params: {},
      filter: { orderType: 'PORT_IN' },
      builtIn: true,
      updatedBy: 'someone',
    });
    expect(calls[0].url).toBe('/api/v1/admin/anomaly-rules/port-ins');
    expect(calls[0].init?.method).toBe('PUT');
    const body = JSON.parse(String(calls[0].init?.body));
    expect(body).toEqual({ kind: 'CUSTOM_COUNT', name: 'Port-ins waiting', enabled: true, warnAt: 1, highAt: 10, params: {}, filter: { orderType: 'PORT_IN' } });
  });
});
