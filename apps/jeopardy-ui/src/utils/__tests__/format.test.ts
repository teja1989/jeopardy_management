import { describe, expect, it } from 'vitest';
import { formatShortTime } from '../format';

describe('formatShortTime', () => {
  const now = new Date(2026, 10, 30, 12, 0, 0);
  it('shows only the time for today', () => {
    expect(formatShortTime(new Date(2026, 10, 30, 7, 24).toISOString(), now)).not.toMatch(/Nov/);
  });
  it('always shows the day for any other day, so a deadline next week never reads as today', () => {
    expect(formatShortTime(new Date(2026, 11, 7, 5, 7).toISOString(), now)).toMatch(/Dec/);
    expect(formatShortTime(new Date(2026, 10, 29, 4, 7).toISOString(), now)).toMatch(/Nov/);
  });
  it('handles missing values', () => {
    expect(formatShortTime(null, now)).toBe('—');
  });
});
