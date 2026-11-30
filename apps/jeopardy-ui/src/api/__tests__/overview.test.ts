import { afterEach, describe, expect, it, vi } from 'vitest';
import { getOverviewKpis } from '../client';
import { itemsLine } from '../../components/overview/OverviewTiles';

describe('Overview tiles (005/FR-079)', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('reads the live tiles with the page filters, leaving out empty ones', async () => {
    const calls: string[] = [];
    vi.stubGlobal('fetch', vi.fn(async (url: string) => {
      calls.push(url);
      return new Response('{}', { status: 200, headers: { 'Content-Type': 'application/json' } });
    }));
    await getOverviewKpis({ journeyRole: 'CUSTOMER', orderType: 'SALES_UPGRADE', region: undefined });
    expect(calls[0]).toBe('/api/v1/overview/kpis?journeyRole=CUSTOMER&orderType=SALES_UPGRADE');
  });

  it('describes items as the detail of an order count', () => {
    expect(itemsLine({ orders: 1, items: 5 })).toBe('5 items');
    expect(itemsLine({ orders: 1, items: 1 })).toBe('1 item');
    expect(itemsLine(undefined)).toBe('0 items');
  });
});
