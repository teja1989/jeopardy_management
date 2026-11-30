import React, { useEffect, useState } from 'react';
import { Loader2 } from 'lucide-react';
import { explainEntity, type ExplainResponse } from '../../api/client';

const fmt = (v?: string | null) => (v ? new Date(v).toLocaleString() : '—');

const effectLabel = (f: ExplainResponse['timeline'][number]['effects'][number]): string => {
  if (f.milestoneId) return `${f.milestoneId} → ${f.milestoneStatus ?? f.change}`;
  if (f.falloutId) return `fallout ${f.falloutId} → ${f.falloutStatus ?? f.change}`;
  if (f.entityStatus) return `order → ${f.entityStatus}`;
  return f.change ?? 'updated';
};

const TONE: Record<string, string> = {
  COMPLETED: 'text-[#137333] dark:text-[#81C995]',
  BREACHED: 'text-[#C5221F] dark:text-[#F28B82]',
  JEOPARDY: 'text-[#B06000] dark:text-[#FDD663]',
  WARNING: 'text-[#B06000] dark:text-[#FDD663]',
  IN_FALLOUT: 'text-[#C5221F] dark:text-[#F28B82]',
};

/**
 * The order timeline and "why" (spec 006, FR-012): per milestone what started and completed it, its deadlines and
 * where they came from, and in plain words why it is where it is; below, every stored event in event-time order
 * with the effects it had on this entity.
 */
export const WhyPanel: React.FC<{ entityKey: string }> = ({ entityKey }) => {
  const [data, setData] = useState<ExplainResponse | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let live = true;
    setData(null);
    setError(null);
    explainEntity(entityKey)
      .then((d) => live && setData(d))
      .catch((e) => live && setError(e instanceof Error ? e.message : 'Could not load the explanation'));
    return () => {
      live = false;
    };
  }, [entityKey]);

  if (error) {
    return <div className="p-6 text-xs text-[#C5221F] dark:text-[#F28B82]">{error}</div>;
  }
  if (!data) {
    return (
      <div className="p-6 flex items-center gap-2 text-xs text-[#5F6368] dark:text-[#9AA0A6]">
        <Loader2 className="w-4 h-4 animate-spin" /> Loading the timeline…
      </div>
    );
  }
  return (
    <div className="p-6 space-y-6 text-xs">
      <div className="text-[#5F6368] dark:text-[#9AA0A6]">
        Workflow <span className="font-mono text-[#1F1F1F] dark:text-white">{data.workflow ?? 'none'}</span>
        {data.whyNoWorkflow && <div className="mt-1 text-[#B06000] dark:text-[#FDD663]">{data.whyNoWorkflow}</div>}
      </div>

      <section>
        <h3 className="mb-2 text-[11px] font-semibold uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6]">
          Why each milestone is where it is
        </h3>
        <div className="overflow-x-auto rounded-2xl border border-[#E0E6F0] dark:border-[#333639]">
          <table className="w-full min-w-[720px]">
            <thead className="bg-[#F8FAFD] dark:bg-[#131314] text-left text-[10px] uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6]">
              <tr>
                <th className="px-3 py-2">Milestone</th>
                <th className="px-3 py-2">Status</th>
                <th className="px-3 py-2">Why</th>
                <th className="px-3 py-2">Deadlines</th>
                <th className="px-3 py-2">SLA source</th>
              </tr>
            </thead>
            <tbody>
              {data.milestones.map((m) => (
                <tr key={m.milestoneId} className="border-t border-[#E0E6F0] dark:border-[#333639] align-top">
                  <td className="px-3 py-2 font-medium">{m.displayName ?? m.milestoneId}</td>
                  <td className={`px-3 py-2 font-semibold ${TONE[m.status ?? ''] ?? ''}`}>{m.status}</td>
                  <td className="px-3 py-2">{m.why}</td>
                  <td className="px-3 py-2 whitespace-nowrap text-[#5F6368] dark:text-[#9AA0A6]">
                    {m.warningAt && <div>warn {fmt(m.warningAt)}</div>}
                    {m.breachAt && <div>breach {fmt(m.breachAt)}</div>}
                    {!m.warningAt && !m.breachAt && '—'}
                  </td>
                  <td className="px-3 py-2 text-[#5F6368] dark:text-[#9AA0A6]">{m.slaSource ?? '—'}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </section>

      <section>
        <h3 className="mb-2 text-[11px] font-semibold uppercase tracking-wider text-[#5F6368] dark:text-[#9AA0A6]">
          Timeline (event time, {data.timeline.length} events)
        </h3>
        <ol className="space-y-2">
          {data.timeline.map((e) => (
            <li key={e.eventId} className="rounded-xl border border-[#E0E6F0] dark:border-[#333639] px-3 py-2">
              <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
                <span className="font-mono text-[#5F6368] dark:text-[#9AA0A6]">{fmt(e.eventTime)}</span>
                <span className="font-semibold">{e.type}</span>
                <span className="text-[#5F6368] dark:text-[#9AA0A6]">{e.sourceTopic}</span>
                <span className="ml-auto font-mono text-[10px] text-[#5F6368] dark:text-[#9AA0A6]">{e.eventId}</span>
              </div>
              {e.effects.length > 0 ? (
                <div className="mt-1 flex flex-wrap gap-1.5">
                  {e.effects.map((f, i) => (
                    <span key={i} className="rounded-full bg-[#F0F4F9] dark:bg-[#282A2C] px-2 py-0.5 text-[10px]">
                      {effectLabel(f)}
                    </span>
                  ))}
                </div>
              ) : (
                <div className="mt-1 text-[10px] text-[#5F6368] dark:text-[#9AA0A6]">No effect on this order or item</div>
              )}
            </li>
          ))}
        </ol>
      </section>
    </div>
  );
};
