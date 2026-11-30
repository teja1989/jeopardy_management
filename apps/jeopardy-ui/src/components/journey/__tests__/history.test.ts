import { describe, expect, it } from 'vitest';
import { effectText, eventLabel } from '../HistoryPanel';

describe('006/FR-012 History in words', () => {
  const names = new Map([['O3', 'Order Payment Capture']]);
  it('names the step and says what happened, in the app\'s own words', () => {
    expect(effectText({ milestoneId: 'O3', milestoneStatus: 'COMPLETED' }, names)).toBe('Order Payment Capture → Completed');
    expect(effectText({ milestoneId: 'O3', milestoneStatus: 'JEOPARDY' }, names)).toBe('Order Payment Capture → At risk');
    expect(effectText({ milestoneId: 'O9', milestoneStatus: 'IN_PROGRESS' }, names)).toBe('O9 → Started');
    expect(effectText({ entityStatus: 'IN_PROGRESS' }, names)).toBe('Order → Started');
    expect(effectText({ falloutId: 'F1', falloutStatus: 'RESOLVED' }, names)).toBe('Fallout F1 → Resolved');
  });
  it('event types read as sentences', () => {
    expect(eventLabel('ACTIVITY_COMPLETED')).toBe('Task completed');
    expect(eventLabel('SOME_NEW_EVENT')).toBe('Some new event');
    expect(eventLabel(null)).toBe('Event');
  });
});
