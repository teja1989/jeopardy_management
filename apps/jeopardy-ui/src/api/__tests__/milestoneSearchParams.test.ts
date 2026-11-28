import { afterEach, describe, expect, it, vi } from 'vitest';
import { searchTrackerQueue } from '../client';

function captureFetch() {
  const urls: string[] = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url: string) => {
      urls.push(url);
      return new Response(
        JSON.stringify({ items: [], totalCount: 0, limit: 50, offset: 0 }),
        { status: 200, headers: { 'Content-Type': 'application/json' } },
      );
    }),
  );
  return urls;
}

describe('searchTrackerQueue milestone & journey scope query serialization', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('serializes milestone, milestoneStatus, and journeyRole into /api/v1/tracker/queue', async () => {
    const urls = captureFetch();
    await searchTrackerQueue({
      milestone: 'TMPL_FULFILLMENT_SHIP',
      milestoneStatus: 'ATTENTION',
      journeyRole: 'CUSTOMER',
    });

    expect(urls[0]).toContain('/api/v1/tracker/queue?');
    expect(urls[0]).toContain('milestone=TMPL_FULFILLMENT_SHIP');
    expect(urls[0]).toContain('milestoneStatus=ATTENTION');
    expect(urls[0]).toContain('journeyRole=CUSTOMER');
  });

  it('trims whitespace on milestone and sends explicit milestoneStatus without milestone', async () => {
    const urls = captureFetch();
    await searchTrackerQueue({
      milestone: '  Fulfillment Shipment  ',
      milestoneStatus: 'ACTIVE',
      journeyRole: 'COMPANION',
    });
    await searchTrackerQueue({
      milestoneStatus: 'IN_FALLOUT',
    });

    const first = new URL(urls[0], 'http://localhost');
    expect(first.searchParams.get('milestone')).toBe('Fulfillment Shipment');
    expect(first.searchParams.get('milestoneStatus')).toBe('ACTIVE');
    expect(first.searchParams.get('journeyRole')).toBe('COMPANION');

    const second = new URL(urls[1], 'http://localhost');
    expect(second.searchParams.has('milestone')).toBe(false);
    expect(second.searchParams.get('milestoneStatus')).toBe('IN_FALLOUT');
  });

  it('omits empty milestone, ANY/ALL milestoneStatus, and ALL journeyRole defaults cleanly', async () => {
    const urls = captureFetch();
    await searchTrackerQueue({
      milestone: '   ',
      milestoneStatus: 'ANY',
      journeyRole: 'ALL',
    });
    await searchTrackerQueue({
      milestone: 'TMPL_PAYMENT_CAPTURE',
      milestoneStatus: 'ANY',
    });

    expect(urls[0]).toContain('/api/v1/tracker/queue?');
    expect(urls[0]).not.toContain('milestone=');
    expect(urls[0]).not.toContain('milestoneStatus=');
    expect(urls[0]).not.toContain('journeyRole=');

    expect(urls[1]).toContain('milestone=TMPL_PAYMENT_CAPTURE');
    expect(urls[1]).not.toContain('milestoneStatus=');
    expect(urls[1]).not.toContain('journeyRole=');
  });
});
