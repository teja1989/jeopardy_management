import { afterEach, describe, expect, it, vi } from 'vitest';
import { getExecSummary, getSliceBreakdown, getTimelineHistogram } from '../client';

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

describe('Overview journey scope reaches the API (customer orders vs companion workload)', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('sends journeyRole on exec summary, slice breakdown and trend histogram', async () => {
    const urls = captureFetch();
    await getExecSummary({ hours: 24, journeyRole: 'CUSTOMER' });
    await getSliceBreakdown({ groupBy: 'item_type', journeyRole: 'COMPANION' });
    await getTimelineHistogram({ journeyRole: 'CUSTOMER' });

    expect(urls[0]).toContain('/analytics/exec-summary?');
    expect(urls[0]).toContain('journeyRole=CUSTOMER');
    expect(urls[1]).toContain('journeyRole=COMPANION');
    expect(urls[2]).toContain('/tracker/timeline-histogram?');
    expect(urls[2]).toContain('journeyRole=CUSTOMER');
  });

  it('omits journeyRole when not set so the API default applies', async () => {
    const urls = captureFetch();
    await getExecSummary({ hours: 24 });
    expect(urls[0]).not.toContain('journeyRole');
  });
});
