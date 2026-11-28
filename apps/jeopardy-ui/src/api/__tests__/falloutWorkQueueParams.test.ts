import { afterEach, describe, expect, it, vi } from 'vitest';
import { getFalloutWorkQueue } from '../client';

function captureFetch() {
  const urls: string[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url: string) => {
      urls.push(url);
      return new Response('{}', { status: 200, headers: { 'Content-Type': 'application/json' } });
    }),
  );
  return urls;
}

const params = (url: string) => new URL(url, 'http://x').searchParams;

describe('Fallout work queue query reaches the API', () => {
  afterEach(() => vi.unstubAllGlobals());

  // The endpoint defaults status to OPEN, so "All" must be sent explicitly or resolved fallouts vanish
  // (the focus card for a resolved fallout would silently not render).
  it('sends status=ALL explicitly instead of dropping it', async () => {
    const urls = captureFetch();
    await getFalloutWorkQueue({ status: 'ALL', q: 'FO-1' });
    expect(params(urls[0]).get('status')).toBe('ALL');
    expect(params(urls[0]).get('q')).toBe('FO-1');
  });

  it('sends filters and omits empty ones', async () => {
    const urls = captureFetch();
    await getFalloutWorkQueue({ status: 'OPEN', queue: 'OPS_L1', errorCode: '', journeyRole: 'COMPANION', sort: 'oldest', limit: 50 });
    const p = params(urls[0]);
    expect(urls[0]).toContain('/fallouts?');
    expect(p.get('status')).toBe('OPEN');
    expect(p.get('queue')).toBe('OPS_L1');
    expect(p.get('journeyRole')).toBe('COMPANION');
    expect(p.get('limit')).toBe('50');
    expect(p.has('errorCode')).toBe(false);
  });
});
