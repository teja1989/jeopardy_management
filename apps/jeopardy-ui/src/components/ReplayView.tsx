import React, { useCallback, useEffect, useState } from 'react';
import { History, Loader2, Play, ShieldCheck } from 'lucide-react';
import {
  applyReplayJob,
  createReplayJob,
  getReplayDiffs,
  getReplayJob,
  listReplayJobs,
  replayInFlight,
  replayRequestBody,
  type ReplayDiffDto,
  type ReplayFilter,
  type ReplayJobDto,
} from '../api/client';

const inputCls =
  'w-full rounded-lg border border-[#DDE3EA] dark:border-[#3C4043] bg-white dark:bg-[#131314] px-2 py-1.5 text-xs';
const card = 'rounded-[20px] border border-[#E0E6F0] dark:border-[#333639] bg-white dark:bg-[#1E1F20] p-5';
const fmt = (v?: string | number | null) => (v ? new Date(v).toLocaleString() : '—');

const Stat: React.FC<{ label: string; value?: number; tone?: string }> = ({ label, value, tone }) => (
  <div className="rounded-xl bg-[#F8FAFD] dark:bg-[#131314] px-3 py-2">
    <div className="text-[10px] uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6]">{label}</div>
    <div className={`text-lg font-semibold tabular-nums ${tone ?? ''}`}>{value ?? 0}</div>
  </div>
);

const DiffRow: React.FC<{ d: ReplayDiffDto }> = ({ d }) => (
  <details className="rounded-xl border border-[#E0E6F0] dark:border-[#333639] px-3 py-2">
    <summary className="cursor-pointer flex flex-wrap items-center gap-3 text-xs">
      <span className="font-mono font-semibold">{d.journeyKey}</span>
      <span className="rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] px-2 py-0.5 text-[10px]">{d.changeType}</span>
      {!!d.breachesClosed && <span className="text-[#137333] dark:text-[#81C995]">{d.breachesClosed} breach(es) closed</span>}
      {!!d.breachesAdded && <span className="text-[#C5221F] dark:text-[#F28B82]">{d.breachesAdded} new breach(es)</span>}
      {d.refused && <span className="text-[#B06000] dark:text-[#FDD663]">Refused: {d.refused}</span>}
      {d.applied && <span className="ml-auto text-[10px] text-[#137333] dark:text-[#81C995]">applied</span>}
    </summary>
    <div className="mt-2 space-y-3">
      {(d.entities ?? [])
        .filter((e) => e.changed)
        .map((e) => (
          <div key={e.entityKey} className="text-xs">
            <div className="font-mono">
              {e.entityKey}: {e.statusBefore} → {e.statusAfter}
              {e.workflowBefore !== e.workflowAfter && (
                <span className="ml-2 text-[#5F6368] dark:text-[#9AA0A6]">
                  ({e.workflowBefore} → {e.workflowAfter})
                </span>
              )}
            </div>
            <table className="mt-1 w-full">
              <tbody>
                {(e.milestones ?? [])
                  .filter((m) => m.changed)
                  .map((m) => (
                    <tr key={m.milestoneId} className="border-t border-[#E0E6F0] dark:border-[#333639]">
                      <td className="py-1 pr-3">{m.displayName ?? m.milestoneId}</td>
                      <td className="py-1 pr-3">
                        {m.before?.status}
                        {m.before?.breached ? ' (breached)' : ''} → {m.after?.status}
                        {m.after?.breached ? ' (breached)' : ''}
                      </td>
                      <td className="py-1 text-[#5F6368] dark:text-[#9AA0A6]">
                        breach {fmt(m.before?.breachAt)} → {fmt(m.after?.breachAt)}
                      </td>
                    </tr>
                  ))}
              </tbody>
            </table>
          </div>
        ))}
    </div>
  </details>
);

/**
 * Replay (spec 006, FR-011): rebuild journeys from their stored events on the latest published workflows. Anyone
 * signed in starts a dry-run and reads its diff; only an admin applies it. Applying never re-sends past alerts.
 */
export const ReplayView: React.FC<{ isAdmin: boolean }> = ({ isAdmin }) => {
  const [orders, setOrders] = useState('');
  const [filter, setFilter] = useState<ReplayFilter>({});
  const [jobs, setJobs] = useState<ReplayJobDto[]>([]);
  const [job, setJob] = useState<ReplayJobDto | null>(null);
  const [diffs, setDiffs] = useState<ReplayDiffDto[]>([]);
  const [changedOnly, setChangedOnly] = useState(true);
  const [busy, setBusy] = useState(false);
  const [msg, setMsg] = useState<string | null>(null);

  const refreshJobs = useCallback(() => {
    listReplayJobs().then(setJobs).catch(() => undefined);
  }, []);

  const open = useCallback(
    async (jobId: string) => {
      const j = await getReplayJob(jobId);
      setJob(j);
      if (j.status !== 'DRY_RUN_REQUESTED' && j.status !== 'DRY_RUNNING') {
        setDiffs(await getReplayDiffs(jobId, changedOnly));
      }
    },
    [changedOnly],
  );

  useEffect(refreshJobs, [refreshJobs]);

  // poll the open job while the engine works on it
  useEffect(() => {
    if (!job || !replayInFlight(job.status)) return undefined;
    const t = window.setInterval(() => {
      void open(job.jobId).then(refreshJobs);
    }, 2000);
    return () => window.clearInterval(t);
  }, [job, open, refreshJobs]);

  useEffect(() => {
    if (job) void getReplayDiffs(job.jobId, changedOnly).then(setDiffs);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [changedOnly]);

  const start = async () => {
    setMsg(null);
    setBusy(true);
    try {
      const created = await createReplayJob(replayRequestBody(orders, filter));
      setJob(created);
      setDiffs([]);
      refreshJobs();
    } catch (e) {
      setMsg(e instanceof Error ? e.message : 'Could not start the dry-run');
    } finally {
      setBusy(false);
    }
  };

  const apply = async () => {
    if (!job) return;
    const s = job.dryRun;
    if (
      !window.confirm(
        `Apply this replay to ${s?.changed ?? 0} journey(s)? ${s?.breachesClosed ?? 0} breach(es) close and ` +
          `${s?.breachesAdded ?? 0} new one(s) appear. No Teams alerts are sent.`,
      )
    )
      return;
    setBusy(true);
    try {
      setJob(await applyReplayJob(job.jobId));
      refreshJobs();
    } catch (e) {
      setMsg(e instanceof Error ? e.message : 'Apply failed');
    } finally {
      setBusy(false);
    }
  };

  const set = (k: keyof ReplayFilter, v: string | boolean) => setFilter((f) => ({ ...f, [k]: v }));

  return (
    <div className="space-y-5">
      <div>
        <h1 className="text-xl font-semibold">Replay</h1>
        <p className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">
          After fixing a workflow or SLA, rebuild orders from their stored events on the latest published version. Run a
          dry-run, check the difference, then an admin applies it. Past breaches are never re-sent to Teams. If a newer
          configuration is published before the apply, the apply stops and asks for a new dry-run.
        </p>
      </div>

      <div className={`${card} grid gap-4 lg:grid-cols-2`}>
        <label className="text-xs space-y-1">
          <span className="font-semibold">Order numbers</span>
          <textarea
            className={`${inputCls} h-28 font-mono`}
            placeholder="ORD-1001, ORD-1002 (up to 500)"
            value={orders}
            onChange={(e) => setOrders(e.target.value)}
          />
        </label>
        <div className="space-y-2 text-xs">
          <div className="font-semibold">…or a filter (used when no order numbers are given)</div>
          <div className="grid grid-cols-2 gap-2">
            <input className={inputCls} placeholder="Order type" value={filter.orderType ?? ''} onChange={(e) => set('orderType', e.target.value)} />
            <input className={inputCls} placeholder="Workflow id" value={filter.blueprintId ?? ''} onChange={(e) => set('blueprintId', e.target.value)} />
            <input className={inputCls} placeholder="Status" value={filter.status ?? ''} onChange={(e) => set('status', e.target.value)} />
            <label className="flex items-center gap-2">
              <input type="checkbox" checked={!!filter.breachedOnly} onChange={(e) => set('breachedOnly', e.target.checked)} />
              Breached only
            </label>
            <label className="space-y-0.5">
              <span className="text-[10px] text-[#5F6368] dark:text-[#9AA0A6]">Created from</span>
              <input
                type="datetime-local"
                className={inputCls}
                onChange={(e) => set('createdFrom', e.target.value ? new Date(e.target.value).toISOString() : '')}
              />
            </label>
            <label className="space-y-0.5">
              <span className="text-[10px] text-[#5F6368] dark:text-[#9AA0A6]">Created to</span>
              <input
                type="datetime-local"
                className={inputCls}
                onChange={(e) => set('createdTo', e.target.value ? new Date(e.target.value).toISOString() : '')}
              />
            </label>
          </div>
        </div>
        <div className="lg:col-span-2 flex items-center gap-3">
          <button
            type="button"
            disabled={busy}
            onClick={start}
            className="inline-flex items-center gap-1.5 rounded-full bg-[#1A73E8] px-4 py-2 text-xs font-semibold text-white disabled:opacity-50"
          >
            {busy ? <Loader2 className="w-3.5 h-3.5 animate-spin" /> : <Play className="w-3.5 h-3.5" />} Start dry-run
          </button>
          {msg && <span className="text-xs text-[#C5221F] dark:text-[#F28B82]">{msg}</span>}
        </div>
      </div>

      {job && (
        <div className={`${card} space-y-4`}>
          <div className="flex flex-wrap items-center gap-3 text-xs">
            <span className="font-mono">{job.jobId}</span>
            <span className="rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] px-2 py-0.5 font-semibold">{job.status}</span>
            {replayInFlight(job.status) && <Loader2 className="w-3.5 h-3.5 animate-spin" />}
            <span className="text-[#5F6368] dark:text-[#9AA0A6]">
              {job.bundleVersion ? `config v${job.bundleVersion} · ` : ''}requested by {job.requestedBy}
              {job.approvedBy ? `, approved by ${job.approvedBy}` : ''}
            </span>
            {job.status === 'READY' &&
              (isAdmin ? (
                <button
                  type="button"
                  disabled={busy || !job.dryRun?.changed}
                  onClick={apply}
                  className="ml-auto inline-flex items-center gap-1.5 rounded-full bg-[#137333] px-4 py-2 font-semibold text-white disabled:opacity-50"
                >
                  <ShieldCheck className="w-3.5 h-3.5" /> Apply
                </button>
              ) : (
                <span className="ml-auto text-[#5F6368] dark:text-[#9AA0A6]">An admin applies this dry-run.</span>
              ))}
          </div>
          {job.error && <div className="text-xs text-[#C5221F] dark:text-[#F28B82]">{job.error}</div>}
          {(job.applied ?? job.dryRun) && (
            <div className="grid grid-cols-2 sm:grid-cols-6 gap-2">
              <Stat label="Journeys" value={(job.applied ?? job.dryRun)?.journeys} />
              <Stat label="Changed" value={(job.applied ?? job.dryRun)?.changed} />
              <Stat label="Unchanged" value={(job.applied ?? job.dryRun)?.unchanged} />
              <Stat label="Breaches closed" value={(job.applied ?? job.dryRun)?.breachesClosed} tone="text-[#137333] dark:text-[#81C995]" />
              <Stat label="New breaches" value={(job.applied ?? job.dryRun)?.breachesAdded} tone="text-[#C5221F] dark:text-[#F28B82]" />
              <Stat label="Refused" value={(job.applied ?? job.dryRun)?.refused} tone="text-[#B06000] dark:text-[#FDD663]" />
            </div>
          )}
          <label className="flex items-center gap-2 text-xs">
            <input type="checkbox" checked={changedOnly} onChange={(e) => setChangedOnly(e.target.checked)} />
            Changed only
          </label>
          <div className="space-y-2">
            {diffs.map((d) => (
              <DiffRow key={d._id} d={d} />
            ))}
            {diffs.length === 0 && !replayInFlight(job.status) && (
              <div className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">Nothing to show.</div>
            )}
          </div>
        </div>
      )}

      <div className={card}>
        <div className="mb-2 flex items-center gap-2 text-xs font-semibold">
          <History className="w-4 h-4" /> History
        </div>
        <table className="w-full text-xs">
          <thead className="text-left text-[10px] uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6]">
            <tr>
              <th className="py-1">Created</th>
              <th>Status</th>
              <th>Requested by</th>
              <th>Approved by</th>
              <th>Changed</th>
            </tr>
          </thead>
          <tbody>
            {jobs.map((j) => (
              <tr
                key={j.jobId}
                onClick={() => void open(j.jobId)}
                className="cursor-pointer border-t border-[#E0E6F0] dark:border-[#333639] hover:bg-[#F8FAFD] dark:hover:bg-[#131314]"
              >
                <td className="py-1.5">{fmt(j.createdAt)}</td>
                <td>{j.status}</td>
                <td>{j.requestedBy}</td>
                <td>{j.approvedBy ?? '—'}</td>
                <td className="tabular-nums">{(j.applied ?? j.dryRun)?.changed ?? '—'}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </div>
  );
};
