import React from 'react';
import { AlertOctagon, AlertTriangle, CheckCircle2, Gauge, ShieldAlert, Siren, TrendingUp } from 'lucide-react';
import type { OrderItemCount, OverviewKpis } from '../../api/types';

/**
 * The Overview's tile row (spec 005, FR-079, FR-082). Every number counts customer orders, with items as the detail
 * line, and every tile opens Orders filtered to exactly what it counts. Every open order is in exactly one of On track,
 * At risk and Breached (its worst record), so those three add up to In flight, shown in the header line. A fallout is
 * not a state: "Fallouts open" counts orders with an open fallout whatever their health.
 */
export interface OverviewTilesProps {
  kpis: OverviewKpis | null;
  onInFlight: () => void;
  onOnTrack: () => void;
  onAtRisk: () => void;
  onBreached: () => void;
  onCompleted: () => void;
  onNotStarted: () => void;
  onFallouts: () => void;
}

type Tone = 'neutral' | 'warn' | 'bad' | 'good';

const TONES: Record<Tone, { icon: string; value: string; hover: string }> = {
  neutral: { icon: 'bg-[#E8F0FE] text-[#1A73E8] dark:bg-[#004A77]/70 dark:text-[#8AB4F8]', value: 'text-[#1F1F1F] dark:text-white', hover: 'hover:border-[#1A73E8]/50' },
  warn: { icon: 'bg-[#FEF7E0] text-[#B06000] dark:bg-[#332609] dark:text-[#FDD663]', value: 'text-[#B06000] dark:text-[#FDD663]', hover: 'hover:border-[#F9AB00]/60' },
  bad: { icon: 'bg-[#FCE8E6] text-[#C5221F] dark:bg-[#3C1919] dark:text-[#F28B82]', value: 'text-[#C5221F] dark:text-[#F28B82]', hover: 'hover:border-[#C5221F]/50' },
  good: { icon: 'bg-[#E6F4EA] text-[#137333] dark:bg-[#132E1C] dark:text-[#81C995]', value: 'text-[#137333] dark:text-[#81C995]', hover: '' },
};

export function itemsLine(c: OrderItemCount | undefined, noun = 'item'): string {
  const n = c?.items ?? 0;
  return `${n.toLocaleString()} ${noun}${n === 1 ? '' : 's'}`;
}

const Tile: React.FC<{
  label: string;
  value: React.ReactNode;
  detail: string;
  icon: React.ReactNode;
  tone: Tone;
  title: string;
  onClick?: () => void;
}> = ({ label, value, detail, icon, tone, title, onClick }) => {
  const t = TONES[tone];
  const body = (
    <>
      <div className="flex items-center justify-between gap-2">
        <span className="text-xs font-medium text-[#5F6368] dark:text-[#9AA0A6]">{label}</span>
        <span className={`w-9 h-9 rounded-full flex items-center justify-center shrink-0 ${t.icon}`}>{icon}</span>
      </div>
      <div className={`mt-2 font-display text-3xl font-bold tabular-nums tracking-tight ${t.value}`}>{value}</div>
      <div className="mt-1 text-xs text-[#5F6368] dark:text-[#9AA0A6]">{detail}</div>
    </>
  );
  const cls = `text-left rounded-[20px] border border-[#E0E6F0] dark:border-[#333639] bg-white dark:bg-[#1E1F20] p-5 shadow-[0_1px_2px_rgba(16,24,40,0.04)] transition`;
  return onClick ? (
    <button type="button" title={title} onClick={onClick} className={`${cls} hover:shadow-md ${t.hover}`}>
      {body}
    </button>
  ) : (
    <div title={title} className={cls}>
      {body}
    </div>
  );
};

const ic = 'w-[17px] h-[17px]';

function plural(n: number, noun: string): string {
  return `${n.toLocaleString()} ${noun}${n === 1 ? '' : 's'}`;
}

export function formatAttainment(pct: number | null | undefined): string {
  return pct == null ? '—' : `${pct.toFixed(1)}%`;
}

export const OverviewTiles: React.FC<OverviewTilesProps> = ({
  kpis, onInFlight, onOnTrack, onAtRisk, onBreached, onCompleted, onNotStarted, onFallouts,
}) => {
  const k = kpis;
  const n = (c?: OrderItemCount) => (c?.orders ?? 0).toLocaleString();
  const stuck = k?.stuck.orders ?? 0;
  const notStarted = k?.notStarted.orders ?? 0;
  const link = 'font-semibold text-[#1A73E8] dark:text-[#8AB4F8] hover:underline';
  return (
    <div className="space-y-3" data-testid="overview-tiles">
      <div className="flex flex-wrap items-baseline gap-x-2 gap-y-1 text-sm text-[#5F6368] dark:text-[#9AA0A6]" data-testid="overview-inflight">
        <button type="button" onClick={onInFlight} className={link} title="Orders not yet completed or cancelled: On track + At risk + Breached">
          {n(k?.inFlight)} orders in flight
        </button>
        <span>· {itemsLine(k?.inFlight)}</span>
        {notStarted > 0 && (
          <>
            <span>·</span>
            <button type="button" onClick={onNotStarted} className={link} title="Arrived but no milestone has started; not counted in the tiles">
              {plural(notStarted, 'order')} not started
            </button>
          </>
        )}
      </div>
      <div className="grid grid-cols-2 lg:grid-cols-3 xl:grid-cols-6 gap-4">
        <Tile label="On track" value={n(k?.onTrack)} detail={`orders · ${itemsLine(k?.onTrack)}`}
          icon={<TrendingUp className={ic} />} tone="neutral" onClick={onOnTrack}
          title="Running within every deadline (including orders in fallout that are still within them)" />
        <Tile label="At risk" value={n(k?.atRisk)} detail={`orders · ${itemsLine(k?.atRisk)}`}
          icon={<AlertTriangle className={ic} />} tone={(k?.atRisk.orders ?? 0) > 0 ? 'warn' : 'neutral'} onClick={onAtRisk}
          title="A running milestone passed its warning or jeopardy time, not yet its breach deadline" />
        <Tile label="Breached" value={n(k?.breached)}
          detail={`orders · ${plural(k?.breachedMilestones ?? 0, 'milestone')}${stuck > 0 ? ` · ${stuck.toLocaleString()} stuck` : ''}`}
          icon={<AlertOctagon className={ic} />} tone={(k?.breached.orders ?? 0) > 0 ? 'bad' : 'neutral'} onClick={onBreached}
          title={`A running milestone passed its breach deadline${stuck > 0 ? '. Stuck: overdue by half its SLA again with no event since' : ''}`} />
        <Tile label="Completed" value={n(k?.completed)} detail={`orders · ${itemsLine(k?.completed)}`}
          icon={<CheckCircle2 className={ic} />} tone="good" onClick={onCompleted}
          title="Orders placed in the selected period that have finished" />
        <Tile label="Fallouts open" value={n(k?.inFallout)} detail={`orders · ${itemsLine(k?.inFallout)}`}
          icon={<ShieldAlert className={ic} />} tone={(k?.inFallout.orders ?? 0) > 0 ? 'bad' : 'neutral'} onClick={onFallouts}
          title="Orders with an open fallout, whatever their health; opens the work queues" />
        <Tile label="SLA attainment" value={formatAttainment(k?.slaAttainmentPct)}
          detail={k && k.completed.orders > 0 ? `${k.completedOnTime.toLocaleString()} of ${plural(k.completed.orders, 'order')} on time` : 'no completed orders yet'}
          icon={<Gauge className={ic} />} tone="good"
          title="Completed orders with no milestone past its deadline" />
        {(k?.rules ?? []).map((r) => (
          <Tile key={r.ruleId} label={r.name} value={r.total.toLocaleString()} detail="matching your rule"
            icon={<Siren className={ic} />} tone={r.severity === 'HIGH' ? 'bad' : 'warn'}
            title="A custom order rule (Admin → Anomaly rules)" />
        ))}
      </div>
    </div>
  );
};
