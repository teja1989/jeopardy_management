import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { AlertTriangle, ArrowRightLeft, ChevronRight, Hand, Repeat, Search } from 'lucide-react';
import { getFalloutWorkQueue } from '../../api/client';
import type { FalloutWorkItem, FalloutWorkQueueResponse, JourneyScopeParam } from '../../api/types';
import { formatDurationMs } from '../../utils/format';
import { ActiveFilterChips, type ActiveFilter } from '../filters/ActiveFilterChips';
import { ScopeToggle, scopeLabel } from '../filters/ScopeToggle';
import { MoveFalloutDialog } from './MoveFalloutDialog';

/**
 * Fallout work queue: the list ops agents work from. One row per fallout, oldest open first, with what failed,
 * where, for how long, who owns it, and whether it is a repeat or part of an incident storm.
 */

type StatusGroup = 'OPEN' | 'RESOLVED' | 'ALL';
const PAGE = 50;
const QUEUE_KEY = 'jeopardy-fallout-queue';

function readStored(key: string): string {
  try {
    return window.localStorage.getItem(key) ?? '';
  } catch {
    return '';
  }
}

function writeStored(key: string, value: string) {
  try {
    if (value) window.localStorage.setItem(key, value);
    else window.localStorage.removeItem(key);
  } catch {
    // storage unavailable: keep in-memory value only
  }
}

function pretty(code: string | null | undefined): string {
  if (!code) return '—';
  return code
    .toLowerCase()
    .split('_')
    .map((w) => (w ? w[0].toUpperCase() + w.slice(1) : w))
    .join(' ');
}

function ageMs(item: FalloutWorkItem, now: number): number | null {
  const start = item.openedAt ? Date.parse(item.openedAt) : NaN;
  if (!Number.isFinite(start)) return null;
  const end = item.resolvedAt ? Date.parse(item.resolvedAt) : now;
  return Math.max(0, end - start);
}

function ageTone(ms: number | null, open: boolean): string {
  if (!open || ms === null) return 'text-[#5F6368] dark:text-[#9AA0A6]';
  if (ms >= 24 * 3600_000) return 'text-[#C5221F] dark:text-[#F28B82] font-semibold';
  if (ms >= 4 * 3600_000) return 'text-[#B06000] dark:text-[#FDD663] font-semibold';
  return 'text-[#1F1F1F] dark:text-[#E3E3E3]';
}

interface FalloutWorkQueueProps {
  onOpenFallout: (item: FalloutWorkItem) => void;
  refreshToken?: number;
  /** Opens the queue pre-filtered (e.g. from an incident card). A new nonce re-applies the same code. */
  preset?: { errorCode: string; nonce: number } | null;
  /** Signed-in admin/operator: may move a fallout to another team. */
  canMove?: boolean;
}

export const FalloutWorkQueue: React.FC<FalloutWorkQueueProps> = ({ onOpenFallout, refreshToken, preset, canMove = false }) => {
  const [moveTarget, setMoveTarget] = useState<FalloutWorkItem | null>(null);
  const [status, setStatus] = useState<StatusGroup>('OPEN');
  const [queue, setQueueState] = useState<string>(() => readStored(QUEUE_KEY));
  const [errorCode, setErrorCode] = useState('');
  const [scope, setScope] = useState<JourneyScopeParam>('ALL');
  const [search, setSearch] = useState('');
  const [searchDraft, setSearchDraft] = useState('');
  const [sort, setSort] = useState<'oldest' | 'newest'>('oldest');
  const [limit, setLimit] = useState(PAGE);
  const [data, setData] = useState<FalloutWorkQueueResponse | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [now, setNow] = useState(() => Date.now());

  const setQueue = useCallback((q: string) => {
    setQueueState(q);
    writeStored(QUEUE_KEY, q);
  }, []);

  const load = useCallback(async () => {
    try {
      const res = await getFalloutWorkQueue({
        status,
        queue: queue || undefined,
        errorCode: errorCode || undefined,
        journeyRole: scope,
        q: search || undefined,
        sort,
        limit,
      });
      setData(res);
      setError(null);
    } catch (e) {
      setError(e instanceof Error ? e.message : 'Could not load fallouts');
    } finally {
      setLoading(false);
      setNow(Date.now());
    }
  }, [status, queue, errorCode, scope, search, sort, limit]);

  useEffect(() => {
    setLoading(true);
    void load();
    const t = window.setInterval(() => void load(), 30_000);
    return () => window.clearInterval(t);
  }, [load, refreshToken]);

  // Debounced search
  useEffect(() => {
    const t = window.setTimeout(() => setSearch(searchDraft.trim()), 350);
    return () => window.clearTimeout(t);
  }, [searchDraft]);

  useEffect(() => {
    if (!preset) return;
    // Show every open fallout behind the incident: drop the queue view for this visit without forgetting the saved one.
    setStatus('OPEN');
    setQueueState('');
    setScope('ALL');
    setSearchDraft('');
    setSearch('');
    setErrorCode(preset.errorCode);
    setLimit(PAGE);
  }, [preset]);

  const resetAll = () => {
    setStatus('OPEN');
    setQueue('');
    setErrorCode('');
    setScope('ALL');
    setSearchDraft('');
    setSearch('');
    setLimit(PAGE);
  };

  /** Configured team display name when known, else a prettified queue code. */
  const teamName = useCallback(
    (code: string | null | undefined): string =>
      (code &&
        ((data?.queueStats ?? []).find((q) => q.assignedQueue === code)?.displayName ??
          (data?.queues ?? []).find((f) => f.value === code)?.label)) ||
      pretty(code),
    [data],
  );
  const activeFilters: ActiveFilter[] = [
    status !== 'OPEN' && { key: 'status', label: 'Status', value: pretty(status), onRemove: () => setStatus('OPEN') },
    queue && { key: 'queue', label: 'Team', value: teamName(queue), onRemove: () => setQueue('') },
    errorCode && { key: 'error', label: 'Error code', value: errorCode, onRemove: () => setErrorCode('') },
    scope !== 'ALL' && { key: 'scope', label: 'Orders', value: scopeLabel(scope), onRemove: () => setScope('ALL') },
    search && { key: 'search', label: 'Search', value: search, onRemove: () => { setSearchDraft(''); setSearch(''); } },
  ].filter((f): f is ActiveFilter => Boolean(f));

  const queueStats = useMemo(() => (data?.queueStats ?? []).slice(0, 12), [data]);
  const selectCls =
    'rounded-full border border-[#DDE3EA] dark:border-[#3C4043] bg-white dark:bg-[#131314] px-3 py-1.5 text-xs text-[#1F1F1F] dark:text-[#E3E3E3] focus:outline-none focus:ring-2 focus:ring-[#1A73E8]/30';

  return (
    <div className="space-y-4">
      {/* Per-queue load (from PostgreSQL): click to filter */}
      {queueStats.length > 0 && (
        <div className="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-4 gap-3">
          {queueStats.map((qs) => {
            const selected = queue === qs.assignedQueue;
            const oldest = qs.oldestOpenAt ? now - Date.parse(qs.oldestOpenAt) : null;
            return (
              <button
                key={qs.assignedQueue}
                type="button"
                onClick={() => setQueue(selected ? '' : qs.assignedQueue)}
                aria-pressed={selected}
                className={`text-left rounded-2xl border px-4 py-3 transition ${
                  selected
                    ? 'border-[#1A73E8] bg-[#EEF4FD] dark:bg-[#0B2A44]'
                    : 'border-[#E0E6F0] dark:border-[#333639] bg-white dark:bg-[#1E1F20] hover:border-[#A8C7FA]'
                }`}
              >
                <div className="flex items-baseline justify-between gap-2">
                  <span className="text-sm font-semibold text-[#1F1F1F] dark:text-white truncate">{qs.displayName ?? pretty(qs.assignedQueue)}</span>
                  <span className={`text-lg font-bold tabular-nums ${qs.openCount > 0 ? 'text-[#C5221F] dark:text-[#F28B82]' : 'text-[#5F6368]'}`}>
                    {qs.openCount}
                  </span>
                </div>
                <div className="mt-1 text-xs text-[#5F6368] dark:text-[#9AA0A6]">
                  {qs.openCount > 0 && oldest !== null ? `Oldest open ${formatDurationMs(oldest)} · ` : 'Nothing open · '}
                  {qs.avgMttrMs ? `MTTR ${formatDurationMs(qs.avgMttrMs)}` : 'No resolutions in 7d'}
                  {qs.p90MttrMs ? ` (p90 ${formatDurationMs(qs.p90MttrMs)})` : ''}
                </div>
              </button>
            );
          })}
        </div>
      )}

      <div className="rounded-[24px] border border-[#E0E6F0] dark:border-[#333639] bg-white dark:bg-[#1E1F20] overflow-hidden">
        {/* Filter bar: same building blocks as Overview and Orders */}
        <div className="p-4 space-y-3 border-b border-[#E0E6F0] dark:border-[#333639]">
          <div className="flex flex-wrap items-center gap-2">
            <label className="relative flex-1 min-w-[220px] max-w-md">
              <span className="sr-only">Search fallouts</span>
              <Search className="absolute left-3 top-1/2 -translate-y-1/2 w-4 h-4 text-[#5F6368]" aria-hidden="true" />
              <input
                value={searchDraft}
                onChange={(e) => setSearchDraft(e.target.value)}
                placeholder="Search order #, customer, fallout ID, error code"
                className="w-full rounded-full border border-[#DDE3EA] dark:border-[#3C4043] bg-[#F8FAFD] dark:bg-[#131314] pl-9 pr-3 py-2 text-sm"
              />
            </label>
            <select aria-label="Team" value={queue} onChange={(e) => setQueue(e.target.value)} className={selectCls}>
              <option value="">All teams</option>
              {(data?.queues ?? []).map((f) => (
                <option key={f.value} value={f.value}>
                  {f.label ?? pretty(f.value)} ({f.openCount})
                </option>
              ))}
              {queue && !(data?.queues ?? []).some((f) => f.value === queue) && <option value={queue}>{teamName(queue)}</option>}
            </select>
            <select aria-label="Error code" value={errorCode} onChange={(e) => setErrorCode(e.target.value)} className={selectCls}>
              <option value="">All error codes</option>
              {(data?.errorCodes ?? []).map((f) => (
                <option key={f.value} value={f.value}>
                  {f.value} ({f.openCount})
                </option>
              ))}
              {errorCode && !(data?.errorCodes ?? []).some((f) => f.value === errorCode) && <option value={errorCode}>{errorCode}</option>}
            </select>
            <ScopeToggle value={scope} onChange={setScope} ariaLabel="Order scope" />
            <div role="radiogroup" aria-label="Fallout status" className="inline-flex rounded-full border border-[#E0E6F0] dark:border-[#333639] p-0.5">
              {(['OPEN', 'RESOLVED', 'ALL'] as const).map((s) => (
                <button
                  key={s}
                  type="button"
                  role="radio"
                  aria-checked={status === s}
                  onClick={() => setStatus(s)}
                  className={`rounded-full px-3 py-1.5 text-xs font-semibold ${
                    status === s ? 'bg-[#D3E3FD] text-[#041E49] dark:bg-[#004A77] dark:text-[#D3E3FD]' : 'text-[#444746] dark:text-[#C4C7C5]'
                  }`}
                >
                  {s === 'OPEN' ? 'Open' : s === 'RESOLVED' ? 'Resolved' : 'All'}
                </button>
              ))}
            </div>
            <label className="ml-auto inline-flex items-center gap-1.5 text-xs text-[#5F6368] dark:text-[#9AA0A6]">
              Sort
              <select aria-label="Sort" value={sort} onChange={(e) => setSort(e.target.value as 'oldest' | 'newest')} className={selectCls}>
                <option value="oldest">Oldest first</option>
                <option value="newest">Newest first</option>
              </select>
            </label>
          </div>
          <ActiveFilterChips filters={activeFilters} onReset={resetAll} />
        </div>

        {error && !data ? (
          <div role="alert" className="p-6 text-sm text-[#C5221F]">
            Couldn&apos;t load fallouts: {error}{' '}
            <button type="button" onClick={() => void load()} className="font-semibold underline">
              Retry
            </button>
          </div>
        ) : loading && !data ? (
          <div className="p-6 space-y-3 animate-pulse" aria-busy="true">
            {[0, 1, 2, 3].map((i) => (
              <div key={i} className="h-10 rounded-xl bg-[#EEF2F7] dark:bg-[#282A2C]" />
            ))}
          </div>
        ) : (data?.items ?? []).length === 0 ? (
          <div className="p-10 text-center text-sm text-[#5F6368] dark:text-[#9AA0A6]">
            {status === 'OPEN' && activeFilters.length === 0
              ? 'No open fallouts. Nothing is blocked right now.'
              : 'No fallouts match these filters.'}
          </div>
        ) : (
          <div className="overflow-x-auto">
            <table className="w-full text-sm">
              <thead>
                <tr className="text-left text-xs uppercase tracking-wide text-[#5F6368] dark:text-[#9AA0A6] border-b border-[#E0E6F0] dark:border-[#333639]">
                  <th className="py-2.5 pl-5 pr-3 font-semibold">{status === 'RESOLVED' ? 'Took' : 'Open for'}</th>
                  <th className="py-2.5 px-3 font-semibold">Order</th>
                  <th className="py-2.5 px-3 font-semibold">What failed</th>
                  <th className="py-2.5 px-3 font-semibold">Team</th>
                  <th className="py-2.5 px-3 font-semibold">Flags</th>
                  <th className="py-2.5 pr-5 pl-3" aria-label="Open" />
                </tr>
              </thead>
              <tbody className="divide-y divide-[#EEF2F7] dark:divide-[#282A2C]">
                {(data?.items ?? []).map((it) => {
                  const open = it.falloutStatus !== 'RESOLVED' && it.falloutStatus !== 'CANCELLED';
                  const age = ageMs(it, now);
                  const isCompanion = it.journeyRole === 'COMPANION';
                  return (
                    <tr
                      key={it.falloutId}
                      onClick={() => onOpenFallout(it)}
                      className="cursor-pointer hover:bg-[#F8FAFD] dark:hover:bg-[#282A2C]/60"
                    >
                      <td className={`py-3 pl-5 pr-3 whitespace-nowrap tabular-nums ${ageTone(age, open)}`}>
                        {age === null ? '—' : formatDurationMs(age)}
                        {!open && it.resolutionAction && (
                          <div className="text-xs font-normal text-[#5F6368] dark:text-[#9AA0A6]">{pretty(it.resolutionAction)}</div>
                        )}
                      </td>
                      <td className="py-3 px-3">
                        <div className="font-mono text-[13px] font-semibold text-[#1F1F1F] dark:text-white">{it.entityKey}</div>
                        <div className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">
                          {isCompanion && it.anchorOrderId ? `Companion of ${it.anchorOrderId}` : pretty(it.orderType)}
                          {it.customerId ? ` · ${it.customerId}` : ''}
                        </div>
                      </td>
                      <td className="py-3 px-3 max-w-[360px]">
                        <div className="font-mono text-xs font-semibold text-[#C5221F] dark:text-[#F28B82]">{it.errorCode ?? 'UNCLASSIFIED'}</div>
                        <div className="text-xs text-[#3C4043] dark:text-[#C4C7C5] truncate" title={it.message ?? undefined}>
                          {it.milestoneName ?? pretty(it.templateId)}
                        </div>
                      </td>
                      <td className="py-3 px-3 text-xs whitespace-nowrap">
                        <div>{it.assignedQueueName ?? pretty(it.assignedQueue)}</div>
                        {it.assignmentSource === 'MANUAL' && (
                          <div className="inline-flex items-center gap-1 text-[11px] text-[#7627BB] dark:text-[#D7AEFB]">
                            <Hand className="w-3 h-3" aria-hidden="true" /> Moved by hand
                          </div>
                        )}
                        {it.assignmentSource === 'RULE' && it.eventQueue && it.eventQueue !== it.assignedQueue && (
                          <div className="text-[11px] text-[#5F6368] dark:text-[#9AA0A6]" title={`The event said ${it.eventQueue}`}>
                            By routing rule
                          </div>
                        )}
                      </td>
                      <td className="py-3 px-3">
                        <div className="flex flex-wrap gap-1.5">
                          {it.repeat && (
                            <span
                              className="inline-flex items-center gap-1 rounded-full bg-[#F3E8FD] dark:bg-[#2D1B3E] px-2 py-0.5 text-xs font-semibold text-[#7627BB] dark:text-[#D7AEFB]"
                              title={it.previousFalloutId ? `Returned after ${it.previousFalloutId} was resolved` : 'Same failure returned after a fix'}
                            >
                              <Repeat className="w-3 h-3" aria-hidden="true" /> Repeat #{it.occurrenceCount}
                            </span>
                          )}
                          {it.incidentId && (
                            <span
                              className="inline-flex items-center gap-1 rounded-full bg-[#FCE8E6] dark:bg-[#3C1919] px-2 py-0.5 text-xs font-semibold text-[#C5221F] dark:text-[#F28B82]"
                              title={it.incidentTitle ?? undefined}
                            >
                              <AlertTriangle className="w-3 h-3" aria-hidden="true" /> {it.incidentId}
                            </span>
                          )}
                        </div>
                      </td>
                      <td className="py-3 pr-5 pl-3 text-right whitespace-nowrap">
                        {canMove && open && (
                          <button
                            type="button"
                            onClick={(e) => {
                              e.stopPropagation();
                              setMoveTarget(it);
                            }}
                            aria-label={`Move fallout ${it.falloutId} to another team`}
                            className="mr-3 inline-flex items-center gap-1 rounded text-xs font-semibold text-[#5F6368] dark:text-[#9AA0A6] hover:text-[#1967D2] focus-visible:outline focus-visible:outline-2 focus-visible:outline-[#1A73E8]"
                          >
                            <ArrowRightLeft className="w-3.5 h-3.5" aria-hidden="true" /> Move
                          </button>
                        )}
                        <button
                          type="button"
                          onClick={(e) => {
                            e.stopPropagation();
                            onOpenFallout(it);
                          }}
                          aria-label={`Open fallout ${it.falloutId} on ${it.entityKey}`}
                          className="inline-flex items-center gap-0.5 rounded text-xs font-semibold text-[#1967D2] dark:text-[#8AB4F8] hover:underline focus-visible:outline focus-visible:outline-2 focus-visible:outline-[#1A73E8]"
                        >
                          Open <ChevronRight className="w-3.5 h-3.5" aria-hidden="true" />
                        </button>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
            <div className="flex items-center justify-between px-5 py-3 text-xs text-[#5F6368] dark:text-[#9AA0A6]">
              <span>
                Showing {(data?.items ?? []).length} of {data?.totalCount ?? 0}
              </span>
              {(data?.items ?? []).length < (data?.totalCount ?? 0) && (
                <button type="button" onClick={() => setLimit((l) => Math.min(l + PAGE, 200))} className="font-semibold text-[#1967D2] dark:text-[#8AB4F8]">
                  Show more
                </button>
              )}
            </div>
          </div>
        )}
      </div>
      {moveTarget && (
        <MoveFalloutDialog
          falloutId={moveTarget.falloutId}
          entityKey={moveTarget.entityKey}
          currentTeam={moveTarget.assignedQueue}
          movedByHand={moveTarget.assignmentSource === 'MANUAL'}
          onClose={() => setMoveTarget(null)}
          onMoved={() => {
            setMoveTarget(null);
            void load();
          }}
        />
      )}
    </div>
  );
};
