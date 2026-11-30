import type { Health } from '../api/types';

/**
 * 004/FR-049, 005/FR-082: the one place the UI turns a status into what users see. Four states — On track, At risk,
 * Breached, Completed — plus a grey "Not started" (and "Skipped" for cancelled steps). A fallout is never a state: it
 * is shown next to the health as its own red badge.
 *
 * The engine stores `health` on every order, item and milestone. For a record stored before that, the same rule is
 * applied here to its status, so screens never disagree.
 */

export type { Health };

export interface HealthMeta {
  label: string;
  /** pill background, text and border, light and dark */
  pillClass: string;
  dotClass: string;
  /** counted on the Overview tiles (Not started and Skipped are not) */
  counted: boolean;
  /** what it means, in words: the tooltip on every badge */
  hint: string;
  /** where the record is in its life: "In progress" for the three SLA states */
  progress: string;
}

export const HEALTH_META: Record<Health, HealthMeta> = {
  ON_TRACK: {
    label: 'On track',
    pillClass:
      'bg-[#E8F0FE] text-[#1967D2] border-[#1A73E8]/20 dark:bg-[#004A77]/70 dark:text-[#C2E7FF] dark:border-[#8AB4F8]/25',
    dotClass: 'bg-[#1A73E8]',
    counted: true,
    hint: 'In progress, within every deadline',
    progress: 'In progress',
  },
  AT_RISK: {
    label: 'At risk',
    pillClass:
      'bg-[#FEF7E0] text-[#B06000] border-[#F9AB00]/30 dark:bg-[#332609] dark:text-[#FDD663] dark:border-[#FDD663]/25',
    dotClass: 'bg-[#F9AB00]',
    counted: true,
    hint: 'In progress: a step passed its warning time but not its breach deadline',
    progress: 'In progress',
  },
  BREACHED: {
    label: 'Breached',
    pillClass:
      'bg-[#FCE8E6] text-[#C5221F] border-[#D93025]/25 dark:bg-[#3C1919] dark:text-[#F28B82] dark:border-[#F28B82]/25',
    dotClass: 'bg-[#D93025]',
    counted: true,
    hint: 'In progress, SLA breached: a step passed its breach deadline or finished late. It stays breached until the order completes',
    progress: 'In progress',
  },
  COMPLETED: {
    label: 'Completed',
    pillClass:
      'bg-[#E6F4EA] text-[#137333] border-[#1E8E3E]/20 dark:bg-[#132E1C] dark:text-[#81C995] dark:border-[#81C995]/20',
    dotClass: 'bg-[#1E8E3E]',
    counted: true,
    hint: 'Finished',
    progress: 'Completed',
  },
  NOT_STARTED: {
    label: 'Not started',
    pillClass:
      'bg-[#F0F4F9] text-[#5F6368] border-[#DDE3EA] dark:bg-[#282A2C] dark:text-[#9AA0A6] dark:border-[#3C4043]',
    dotClass: 'bg-[#9AA0A6]',
    counted: false,
    hint: 'Nothing has started yet',
    progress: 'Not started',
  },
  SKIPPED: {
    label: 'Skipped',
    pillClass:
      'bg-[#F0F4F9] text-[#5F6368] border-[#DDE3EA] dark:bg-[#282A2C] dark:text-[#9AA0A6] dark:border-[#3C4043]',
    dotClass: 'bg-[#BDC1C6]',
    counted: false,
    hint: 'Cancelled or skipped',
    progress: 'Cancelled',
  },
};

/** The red badge shown beside the health of anything with an open fallout. */
export const FALLOUT_BADGE = {
  label: 'Fallout',
  pillClass:
    'bg-[#D93025] text-white border-transparent dark:bg-[#F28B82] dark:text-[#3C1919]',
};

const HEALTHS = new Set<string>(Object.keys(HEALTH_META));

export function isHealth(value: unknown): value is Health {
  return typeof value === 'string' && HEALTHS.has(value);
}

/** A milestone: its stored health, else from its status and SLA outcome (fallout ignored). */
export function milestoneHealth(m: {
  health?: string | null;
  status?: string | null;
  slaOutcome?: string | null;
}): Health {
  if (isHealth(m.health)) return m.health;
  const s = (m.status || 'PENDING').toUpperCase();
  if (s === 'COMPLETED') return 'COMPLETED';
  if (s === 'CANCELLED' || s === 'SKIPPED') return 'SKIPPED';
  if (s === 'BREACHED' || m.slaOutcome === 'BREACHED_OPEN') return 'BREACHED';
  if (s === 'PENDING' || s === 'NOT_STARTED') return 'NOT_STARTED';
  if (s === 'WARNING' || s === 'JEOPARDY' || s === 'DELAYED') return 'AT_RISK';
  return 'ON_TRACK'; // IN_PROGRESS, ACTIVE, PAUSED, IN_FALLOUT
}

/** An order or item: its stored health, else from its status (fallout ignored). */
export function entityHealth(e: { health?: string | null; status?: string | null }): Health {
  if (isHealth(e.health)) return e.health;
  const s = (e.status || '').toUpperCase();
  if (s === 'COMPLETED') return 'COMPLETED';
  if (s === 'CANCELLED') return 'SKIPPED';
  if (s === 'BREACHED') return 'BREACHED';
  if (s === 'WARNING' || s === 'JEOPARDY' || s === 'DELAYED') return 'AT_RISK';
  if (s === 'PENDING' || s === 'NOT_STARTED') return 'NOT_STARTED';
  return 'ON_TRACK';
}

const RANK: Record<Health, number> = {
  BREACHED: 5,
  AT_RISK: 4,
  ON_TRACK: 3,
  NOT_STARTED: 2,
  COMPLETED: 1,
  SKIPPED: 0,
};

/** The worst of several healths, for an order made of items or a group of orders. */
export function worstHealth(values: Health[]): Health {
  let worst: Health = 'SKIPPED';
  for (const h of values) if (RANK[h] > RANK[worst]) worst = h;
  return worst;
}

/** Label for a completed milestone done after its deadline: "Completed · late". */
export function healthLabel(h: Health, slaOutcome?: string | null): string {
  if (h === 'COMPLETED' && slaOutcome === 'COMPLETED_LATE') return 'Completed · late';
  return HEALTH_META[h].label;
}

/** Why a fallout is shown on this milestone (004/FR-048), in words. */
export function falloutPlacementText(placedBy: string | null | undefined, failedTask: string | null | undefined): string | null {
  const task = failedTask ? `“${failedTask}”` : 'the failed task';
  switch (placedBy) {
    case 'TASK_MATCH':
      return null; // the failure is in this step's own task: nothing to explain
    case 'WAITING_SAME_TRACK':
    case 'WAITING':
      return `${task} is not an open milestone; shown at the step being waited on`;
    case 'ORDER_LEVEL':
      return `${task} could not be tied to a step; shown on the order`;
    default:
      return null;
  }
}

/** "3h 5m" for a span of time ('' for none). */
export function spanText(ms: number): string {
  if (!(ms > 0)) return '';
  const min = Math.round(ms / 60_000);
  if (min < 60) return `${Math.max(1, min)}m`;
  const h = Math.floor(min / 60);
  return h < 48 ? `${h}h ${min % 60}m` : `${Math.floor(h / 24)}d ${h % 24}h`;
}

/**
 * Why a step is where it is, in one sentence (spec 006, FR-012; shown in the step detail, which replaced the old
 * "Timeline & why" table). Uses only what the milestone stores, so it always agrees with the badge beside it.
 */
export function stepWhy(
  m: {
    status?: string | null;
    health?: string | null;
    slaOutcome?: string | null;
    startedAt?: string | null;
    completedAt?: string | null;
    slaWarningAt?: string | null;
    slaBreachAt?: string | null;
    lateByMs?: number | null;
    slaJeopardyAt?: string | null;
    lastErrorCode?: string | null;
  } | null,
  previousTitle: string | null,
  previousDone: boolean,
  now: number = Date.now(),
): string {
  if (!m || !m.startedAt && milestoneHealth(m) === 'NOT_STARTED') {
    return previousTitle && !previousDone ? `Waiting for ${previousTitle}` : 'Waiting for its start event';
  }
  const h = milestoneHealth(m);
  const t = (iso?: string | null) => (iso ? new Date(iso).getTime() : NaN);
  if (h === 'COMPLETED') {
    if (m.slaOutcome === 'COMPLETED_LATE') {
      const late = spanText(m.lateByMs ?? 0);
      return `Finished${late ? ` ${late}` : ''} after its breach deadline`;
    }
    const took = spanText(t(m.completedAt) - t(m.startedAt));
    return `Finished${took ? ` in ${took}` : ''}, within its deadline`;
  }
  if (h === 'SKIPPED') return 'Cancelled or skipped';
  if ((m.status || '').toUpperCase() === 'PAUSED') return 'Paused: its deadlines move when it resumes';
  const toBreach = t(m.slaBreachAt) - now;
  if (h === 'BREACHED') {
    const over = spanText(-toBreach);
    return `Past its breach deadline${over ? ` by ${over}` : ''}`;
  }
  const left = spanText(toBreach);
  if (h === 'AT_RISK') return `${riskCause(m, now)}${left ? `; breach deadline in ${left}` : ''}`;
  return left ? `Within its deadlines; breach deadline in ${left}` : 'In progress; no deadline set';
}

/** Codes the engine itself raises, in words; a code from a source system (a fallout's error code) is shown as is. */
const ENGINE_CODES: Record<string, string> = {
  POST_FALLOUT_STALL: 'No progress after the fallout was fixed',
  SLA_BREACHED: 'Past its breach deadline',
  SLA_JEOPARDY: 'Passed its jeopardy time',
  SLA_WARNING: 'Passed its warning time',
};

export function codeText(code: string | null | undefined): string {
  if (!code) return '';
  return ENGINE_CODES[code.toUpperCase()] ?? code;
}

/**
 * Why a step is at risk: no progress after its fallout was fixed (the engine's recovery watchdog), or a warning or
 * jeopardy time has passed. Resolving a fallout never makes a step healthier by itself: the clock decides.
 */
export function riskCause(
  m: { lastErrorCode?: string | null; slaWarningAt?: string | null; slaJeopardyAt?: string | null },
  now: number = Date.now(),
): string {
  if ((m.lastErrorCode || '').toUpperCase() === 'POST_FALLOUT_STALL') return 'No progress since its fallout was fixed';
  const passed = (iso?: string | null) => Boolean(iso) && new Date(iso as string).getTime() <= now;
  if (passed(m.slaJeopardyAt)) return 'Passed its jeopardy time';
  return 'Passed its warning time';
}
