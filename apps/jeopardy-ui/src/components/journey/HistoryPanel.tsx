import React, { useEffect, useMemo, useState } from 'react';
import { ChevronDown, ChevronRight, Loader2 } from 'lucide-react';
import { explainEntity, type ExplainEvent, type ExplainResponse } from '../../api/client';
import type { RawEventDto } from '../../api/types';
import { formatDayTime } from '../../utils/format';

/** A stored status in words, as the rest of the app shows it (004/FR-049). */
const STATUS_WORDS: Record<string, string> = {
  PENDING: 'Not started',
  IN_PROGRESS: 'Started',
  ACTIVE: 'Started',
  COMPLETED: 'Completed',
  WARNING: 'At risk',
  JEOPARDY: 'At risk',
  BREACHED: 'Breached',
  IN_FALLOUT: 'Fallout opened',
  PAUSED: 'Paused',
  CANCELLED: 'Cancelled',
  SKIPPED: 'Skipped',
  OPEN: 'Opened',
  RESOLVED: 'Resolved',
};

const EVENT_WORDS: Record<string, string> = {
  ORDER_SUBMITTED: 'Order submitted',
  PROCESS_STARTED: 'Workflow started',
  PROCESS_COMPLETED: 'Workflow completed',
  ACTIVITY_STARTED: 'Task started',
  ACTIVITY_COMPLETED: 'Task completed',
  FALLOUT_OPENED: 'Fallout opened',
  FALLOUT_RESOLVED: 'Fallout resolved',
  FALLOUT_UPDATED: 'Fallout updated',
};

const words = (raw?: string | null) =>
  raw ? STATUS_WORDS[raw.toUpperCase()] ?? raw.charAt(0) + raw.slice(1).toLowerCase().replace(/_/g, ' ') : 'updated';

export const eventLabel = (type?: string | null) =>
  type ? EVENT_WORDS[type.toUpperCase()] ?? words(type) : 'Event';

/** One effect of an event on this order, in words: "Order Payment Capture → Completed". */
export function effectText(f: ExplainEvent['effects'][number], names: Map<string, string>): string {
  if (f.milestoneId) return `${names.get(f.milestoneId) ?? f.milestoneId} → ${words(f.milestoneStatus ?? f.change)}`;
  if (f.falloutId) return `Fallout ${f.falloutId} → ${words(f.falloutStatus ?? f.change)}`;
  if (f.entityStatus) return `Order → ${words(f.entityStatus)}`;
  return words(f.change);
}

/** The task a raw event is about, when its payload names one. */
function taskOf(payloadJson: string | null): string | null {
  if (!payloadJson) return null;
  try {
    const p = JSON.parse(payloadJson) as Record<string, unknown>;
    const v = (p.variables ?? {}) as Record<string, unknown>;
    const t = p.activityName ?? p.activityId ?? v.failedActivityId;
    return typeof t === 'string' ? t : null;
  } catch {
    return null;
  }
}

interface Row {
  eventId: string;
  eventTime: string | null;
  type: string | null;
  source: string | null;
  noise: boolean;
  payloadJson: string | null;
  effects: ExplainEvent['effects'];
}

/**
 * The order's history (spec 006, FR-012): every event, newest first, with what it changed on this order in words.
 * Replaces the old "Timeline & why" and "Technical Audit" tabs, which listed the same events twice. The raw payload of
 * an event opens in place; BPMN noise is hidden unless asked for.
 */
export const HistoryPanel: React.FC<{
  entityKey: string;
  /** the order's events from the audit store (null while loading) */
  rawEvents: RawEventDto[] | null;
  rawWarning?: string | null;
  includeNoise: boolean;
  onIncludeNoise: (v: boolean) => void;
  /** with the replay feature: what each event changed (the explain API) */
  withEffects: boolean;
  meta: Array<{ label: string; value: string }>;
}> = ({ entityKey, rawEvents, rawWarning, includeNoise, onIncludeNoise, withEffects, meta }) => {
  const [explain, setExplain] = useState<ExplainResponse | null>(null);
  const [open, setOpen] = useState<string | null>(null);

  useEffect(() => {
    if (!withEffects) return;
    let live = true;
    setExplain(null);
    explainEntity(entityKey)
      .then((d) => live && setExplain(d))
      .catch(() => live && setExplain(null)); // the list still shows; only the "what changed" chips are missing
    return () => {
      live = false;
    };
  }, [entityKey, withEffects]);

  const names = useMemo(
    () => new Map((explain?.milestones ?? []).map((m) => [m.milestoneId, m.displayName ?? m.milestoneId])),
    [explain],
  );

  const rows = useMemo<Row[]>(() => {
    const byId = new Map<string, Row>();
    for (const e of rawEvents ?? []) {
      byId.set(e.eventId, {
        eventId: e.eventId,
        eventTime: e.eventTime,
        type: e.eventType,
        source: e.sourceTopic || e.sourceDomain,
        noise: e.noise,
        payloadJson: e.payloadJson,
        effects: [],
      });
    }
    for (const e of explain?.timeline ?? []) {
      const r = byId.get(e.eventId);
      if (r) r.effects = e.effects;
      else
        byId.set(e.eventId, {
          eventId: e.eventId,
          eventTime: e.eventTime,
          type: e.type,
          source: e.sourceTopic ?? null,
          noise: false,
          payloadJson: null,
          effects: e.effects,
        });
    }
    return [...byId.values()].sort((a, b) => (b.eventTime ?? '').localeCompare(a.eventTime ?? ''));
  }, [rawEvents, explain]);

  return (
    <div className="p-6 space-y-4 text-xs" data-testid="history-panel">
      <div className="flex flex-wrap items-center gap-x-6 gap-y-1 text-[#5F6368] dark:text-[#9AA0A6]">
        {meta.map((m) => (
          <span key={m.label}>
            {m.label} <span className="font-mono text-[#1F1F1F] dark:text-[#E3E3E3]">{m.value}</span>
          </span>
        ))}
        <label className="ml-auto inline-flex items-center gap-2 cursor-pointer select-none text-[#444746] dark:text-[#C4C7C5]">
          <input
            type="checkbox"
            checked={includeNoise}
            onChange={(e) => onIncludeNoise(e.target.checked)}
            className="rounded border-[#DDE3EA] dark:border-[#333639] text-[#1A73E8] focus:ring-[#1A73E8]"
          />
          Show workflow engine detail
        </label>
      </div>

      {rawEvents === null && rows.length === 0 ? (
        <div className="py-10 flex items-center justify-center gap-2 text-[#5F6368] dark:text-[#9AA0A6]">
          <Loader2 className="w-4 h-4 animate-spin" /> Loading the history…
        </div>
      ) : rows.length === 0 ? (
        <div className="py-10 text-center text-[#5F6368] dark:text-[#9AA0A6]">
          {rawWarning || 'No events recorded for this order yet.'}
        </div>
      ) : (
        <ol className="relative space-y-2 border-l border-[#E0E6F0] dark:border-[#333639] pl-4">
          {rows.map((r) => {
            const expanded = open === r.eventId;
            const task = taskOf(r.payloadJson);
            return (
              <li key={r.eventId} data-testid="history-row">
                <span className="absolute -left-[5px] mt-2.5 h-2.5 w-2.5 rounded-full border-2 border-white dark:border-[#1E1F20] bg-[#1A73E8]" />
                <button
                  type="button"
                  onClick={() => setOpen(expanded ? null : r.eventId)}
                  disabled={!r.payloadJson}
                  className="w-full text-left rounded-xl px-3 py-2 hover:bg-[#F8FAFD] dark:hover:bg-[#131314] disabled:cursor-default"
                  title={r.payloadJson ? 'Show the raw event' : undefined}
                >
                  <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
                    <span className="tabular-nums text-[#5F6368] dark:text-[#9AA0A6] w-28 shrink-0">
                      {formatDayTime(r.eventTime)}
                    </span>
                    <span className="font-semibold text-[#1F1F1F] dark:text-white">{eventLabel(r.type)}</span>
                    {task && <span className="font-mono text-[#444746] dark:text-[#C4C7C5]">{task}</span>}
                    {r.noise && (
                      <span className="rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] px-2 text-[10px] text-[#5F6368]">
                        engine detail
                      </span>
                    )}
                    <span className="ml-auto flex items-center gap-1 text-[10px] text-[#5F6368] dark:text-[#9AA0A6]">
                      {r.source}
                      {r.payloadJson &&
                        (expanded ? <ChevronDown className="w-3.5 h-3.5" /> : <ChevronRight className="w-3.5 h-3.5" />)}
                    </span>
                  </div>
                  {r.effects.length > 0 && (
                    <div className="mt-1 flex flex-wrap gap-1.5 pl-[124px]">
                      {r.effects.map((f, i) => (
                        <span key={i} className="rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] px-2 py-0.5 text-[10px]">
                          {effectText(f, names)}
                        </span>
                      ))}
                    </div>
                  )}
                </button>
                {expanded && r.payloadJson && (
                  <pre className="mt-1 ml-3 rounded-xl bg-[#131314] text-[#E3E3E3] border border-[#333639] p-3 overflow-x-auto text-[11px] leading-relaxed max-h-64">
                    {(() => {
                      try {
                        return JSON.stringify(JSON.parse(r.payloadJson), null, 2);
                      } catch {
                        return r.payloadJson;
                      }
                    })()}
                  </pre>
                )}
              </li>
            );
          })}
        </ol>
      )}
    </div>
  );
};
