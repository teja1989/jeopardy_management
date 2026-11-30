import React, { useCallback, useEffect, useState } from 'react';
import { AlertOctagon, AlertTriangle, CheckCircle2, ChevronDown, ChevronRight, Loader2, RefreshCw } from 'lucide-react';
import { acknowledgeAnomaly, getAttention, getOpenBreaches, getSystemHealth } from '../api/client';
import type { AnomalyDto, AttentionResponse, BreachGroup, OpenBreachesResponse } from '../api/types';

const POLL_MS = 30_000;

export interface AttentionPanelProps {
  /** Opens an order or item in the Orders view. */
  onOpenEntity: (entityKey: string) => void;
  /** WRITE or ADMIN: may acknowledge. */
  canAcknowledge: boolean;
  /** Opens Orders filtered to milestones breached and still open, optionally one milestone (005/FR-076). */
  onInspectBreaches?: (milestone?: string) => void;
  /**
   * orders: the users' Overview (problems with orders, plus the live breach card). system: admin System health
   * (engine behind, sources silent, dead letters, undelivered outbox rows, no workflow matched). Spec 005, FR-078.
   */
  scope?: 'orders' | 'system';
}

const BreachList: React.FC<{ title: string; groups: BreachGroup[]; onPick?: (g: BreachGroup) => void }> = ({ title, groups, onPick }) => (
  <div className="min-w-0">
    <div className="mb-1 text-[10px] font-semibold uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6]">{title}</div>
    {groups.length === 0 ? (
      <div className="text-[11px] text-[#5F6368] dark:text-[#9AA0A6]">None</div>
    ) : (
      <ul className="space-y-0.5">
        {groups.slice(0, 5).map((g) => (
          <li key={g.key} className="flex items-baseline gap-2 text-xs">
            {onPick ? (
              <button type="button" onClick={() => onPick(g)} className="truncate text-left text-[#1967D2] dark:text-[#8AB4F8] hover:underline">
                {g.label}
              </button>
            ) : (
              <span className="truncate">{g.label}</span>
            )}
            <span className="ml-auto font-semibold tabular-nums">{g.count}</span>
            <span className="w-20 shrink-0 text-right text-[10px] text-[#5F6368] dark:text-[#9AA0A6]" title="Oldest overdue">
              {g.oldestBreachedAt ? elapsed(g.oldestBreachedAt) : ''}
            </span>
          </li>
        ))}
      </ul>
    )}
  </div>
);

/** Live count of milestones breached and still open, by milestone, team and order type (005/FR-076). */
export const OpenBreachesCard: React.FC<{ data: OpenBreachesResponse | null; onInspect?: (milestone?: string) => void }> = ({ data, onInspect }) => {
  if (!data) return null;
  return (
    <div className="mt-3 rounded-2xl border border-[#E0E6F0] dark:border-[#333639] bg-[#F8FAFD] dark:bg-[#131314] p-3">
      <div className="mb-2 flex items-center gap-2 text-xs">
        <span className="font-semibold">Breached and still open</span>
        <span className={`rounded-full px-2 py-0.5 font-semibold tabular-nums ${data.total > 0 ? 'bg-[#FCE8E6] text-[#C5221F] dark:bg-[#3C1919] dark:text-[#F28B82]' : 'bg-[#E6F4EA] text-[#137333] dark:bg-[#0F2E1A] dark:text-[#81C995]'}`}>
          {data.total}
        </span>
        {onInspect && data.total > 0 && (
          <button type="button" onClick={() => onInspect()} className="ml-auto text-[11px] text-[#1967D2] dark:text-[#8AB4F8] hover:underline">
            View orders
          </button>
        )}
      </div>
      {data.total > 0 && (
        <div className="grid gap-3 sm:grid-cols-3">
          <BreachList title="By milestone" groups={data.byMilestone} onPick={onInspect ? (g) => onInspect(g.key) : undefined} />
          <BreachList title="By team" groups={data.byTeam} />
          <BreachList title="By order type" groups={data.byOrderType} />
        </div>
      )}
    </div>
  );
};

/** Elapsed time, e.g. "under a minute", "12 min", "3.5 h", "2 d". */
export function elapsed(iso: string | null | undefined): string {
  if (!iso) return '';
  const mins = Math.max(0, Math.round((Date.now() - new Date(iso).getTime()) / 60_000));
  if (mins < 1) return 'under a minute';
  if (mins < 60) return `${mins} min`;
  const h = Math.round(mins / 6) / 10;
  return h < 48 ? `${h} h` : `${Math.round(h / 24)} d`;
}

function measureLabel(a: AnomalyDto): string {
  const n = Number.isInteger(a.measure) ? a.measure : Math.round(a.measure * 10) / 10;
  if (a.unit === 'minutes') return `${n} min`;
  if (a.unit === 'percent') return `${n}% drop`;
  if (a.unit === 'points') return `${n} pts`;
  return `${n}`;
}

/**
 * What needs attention now (spec 005, FR-075): open anomalies, HIGH first. Refreshes every 30 s without a reload.
 */
export const AttentionPanel: React.FC<AttentionPanelProps> = ({ onOpenEntity, canAcknowledge, onInspectBreaches, scope = 'orders' }) => {
  const [data, setData] = useState<AttentionResponse | null>(null);
  const [breaches, setBreaches] = useState<OpenBreachesResponse | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);
  const [open, setOpen] = useState<Record<string, boolean>>({});
  const [acking, setAcking] = useState<string | null>(null);

  const load = useCallback(async () => {
    setLoading(true);
    try {
      const [attention, open] = scope === 'system'
        ? [await getSystemHealth(), null]
        : await Promise.all([getAttention(), getOpenBreaches().catch(() => null)]);
      setData(attention);
      setBreaches(open);
      setError(null);
    } catch (e) {
      setError(e instanceof Error ? e.message : 'Could not load the checks');
    } finally {
      setLoading(false);
    }
  }, [scope]);

  useEffect(() => {
    void load();
    const t = window.setInterval(() => void load(), POLL_MS);
    return () => window.clearInterval(t);
  }, [load]);

  const ack = async (a: AnomalyDto) => {
    setAcking(a.anomalyId);
    try {
      await acknowledgeAnomaly(a.anomalyId);
      await load();
    } finally {
      setAcking(null);
    }
  };

  const items = data?.anomalies ?? [];
  const allClear = data !== null && items.length === 0;

  return (
    <section
      aria-labelledby="attention-heading"
      className="rounded-[24px] border border-[#E0E6F0] dark:border-[#333639] bg-white dark:bg-[#1E1F20] p-5 sm:p-6 shadow-[0_1px_2px_rgba(16,24,40,0.04)]"
    >
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-3">
          <h2 id="attention-heading" className="font-display text-base font-bold text-[#1F1F1F] dark:text-white">
            {scope === 'system' ? 'System health' : 'Orders needing action'}
          </h2>
          {data && data.high > 0 && (
            <span className="rounded-full bg-[#FCE8E6] dark:bg-[#3C1919] px-2.5 py-0.5 text-xs font-semibold text-[#C5221F] dark:text-[#F28B82]">
              {data.high} high
            </span>
          )}
          {data && data.warn > 0 && (
            <span className="rounded-full bg-[#FEF7E0] dark:bg-[#332609] px-2.5 py-0.5 text-xs font-semibold text-[#B06000] dark:text-[#FDD663]">
              {data.warn} warning
            </span>
          )}
        </div>
        <button
          type="button"
          onClick={() => void load()}
          className="inline-flex items-center gap-1.5 rounded-full border border-[#DDE3EA] dark:border-[#3C4043] px-3 py-1 text-xs text-[#444746] dark:text-[#C4C7C5] hover:bg-[#F0F4F9] dark:hover:bg-[#282A2C]"
          aria-label="Refresh"
        >
          {loading ? <Loader2 className="w-3.5 h-3.5 animate-spin" /> : <RefreshCw className="w-3.5 h-3.5" />}
          {data ? (elapsed(data.generatedAt) === 'under a minute' ? 'Checked just now' : `Checked ${elapsed(data.generatedAt)} ago`) : 'Refresh'}
        </button>
      </div>

      {error && (
        <p role="alert" className="mt-3 text-sm text-[#C5221F] dark:text-[#F28B82]">
          {error}
        </p>
      )}

      {scope === 'orders' && <OpenBreachesCard data={breaches} onInspect={onInspectBreaches} />}

      {allClear && (
        <div className="mt-4 flex items-center gap-2 text-sm text-[#137333] dark:text-[#81C995]">
          <CheckCircle2 className="w-4 h-4" />
          {scope === 'system'
            ? 'All checks pass: the engine is keeping up, sources are flowing, nothing is undelivered.'
            : 'No orders need action right now.'}
        </div>
      )}

      {items.length > 0 && (
        <ul className="mt-4 divide-y divide-[#EEF1F5] dark:divide-[#2A2C2E]">
          {items.map((a) => {
            const high = a.severity === 'HIGH';
            const expanded = open[a.anomalyId] ?? high;
            const entities = a.subjects.filter((s) => s.type === 'ENTITY');
            const others = a.subjects.filter((s) => s.type !== 'ENTITY');
            return (
              <li key={a.anomalyId} className="py-3">
                <div className="flex flex-wrap items-start gap-3">
                  <span
                    className={`mt-0.5 shrink-0 ${high ? 'text-[#C5221F] dark:text-[#F28B82]' : 'text-[#B06000] dark:text-[#FDD663]'}`}
                    aria-label={high ? 'High severity' : 'Warning'}
                  >
                    {high ? <AlertOctagon className="w-5 h-5" /> : <AlertTriangle className="w-5 h-5" />}
                  </span>
                  <button
                    type="button"
                    onClick={() => setOpen((o) => ({ ...o, [a.anomalyId]: !expanded }))}
                    className="flex-1 min-w-0 text-left"
                    aria-expanded={expanded}
                  >
                    <div className="flex flex-wrap items-baseline gap-x-2">
                      <span className="text-sm font-semibold text-[#1F1F1F] dark:text-white">{a.name}</span>
                      <span className="font-display text-sm font-bold tabular-nums text-[#1F1F1F] dark:text-white">
                        {measureLabel(a)}
                      </span>
                      <span className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">open for {elapsed(a.openedAt)}</span>
                      {a.status === 'ACKNOWLEDGED' && (
                        <span className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">· acknowledged by {a.acknowledgedBy}</span>
                      )}
                      {a.pagedAt && <span className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">· Teams paged</span>}
                    </div>
                    <div className="mt-0.5 flex items-center gap-1 text-xs text-[#444746] dark:text-[#C4C7C5]">
                      {expanded ? <ChevronDown className="w-3.5 h-3.5" /> : <ChevronRight className="w-3.5 h-3.5" />}
                      {a.detail}
                    </div>
                  </button>
                  {canAcknowledge && a.status === 'OPEN' && (
                    <button
                      type="button"
                      disabled={acking === a.anomalyId}
                      onClick={() => void ack(a)}
                      className="rounded-full border border-[#DDE3EA] dark:border-[#3C4043] px-3 py-1 text-xs font-medium hover:bg-[#F0F4F9] dark:hover:bg-[#282A2C] disabled:opacity-50"
                    >
                      Acknowledge
                    </button>
                  )}
                </div>
                {expanded && (entities.length > 0 || others.length > 0) && (
                  <div className="mt-2 ml-8 flex flex-wrap gap-1.5">
                    {entities.slice(0, 12).map((s) => (
                      <button
                        key={s.key}
                        type="button"
                        title={s.detail ?? undefined}
                        onClick={() => onOpenEntity(s.key)}
                        className="rounded-md bg-[#E8F0FE] dark:bg-[#004A77]/50 px-2 py-0.5 font-mono text-[11px] text-[#1967D2] dark:text-[#C2E7FF] hover:underline"
                      >
                        {s.key}
                      </button>
                    ))}
                    {a.total > Math.min(12, entities.length) && entities.length > 0 && (
                      <span className="px-1 text-[11px] text-[#5F6368] dark:text-[#9AA0A6]">
                        and {a.total - Math.min(12, entities.length)} more
                      </span>
                    )}
                    {others.map((s) => (
                      <span
                        key={s.type + s.key}
                        className="rounded-md bg-[#F1F3F4] dark:bg-[#2A2C2E] px-2 py-0.5 text-[11px] text-[#444746] dark:text-[#C4C7C5]"
                      >
                        <span className="font-mono">{s.key}</span>
                        {s.detail ? ` · ${s.detail}` : ''}
                      </span>
                    ))}
                  </div>
                )}
              </li>
            );
          })}
        </ul>
      )}
    </section>
  );
};
