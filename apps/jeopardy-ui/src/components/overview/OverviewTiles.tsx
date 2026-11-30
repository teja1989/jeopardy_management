import React from 'react';
import { AlertOctagon, AlertTriangle, CheckCircle2, Hourglass, Layers, PauseCircle, ShieldAlert, Siren } from 'lucide-react';
import type { OrderItemCount, OverviewKpis } from '../../api/types';

/**
 * The Overview's tile row (spec 005, FR-079). Every number counts customer orders, with items as the detail line, and
 * every tile opens Orders filtered to exactly what it counts. "At risk" never includes breached orders.
 */
export interface OverviewTilesProps {
  kpis: OverviewKpis | null;
  slaPct: string;
  milestonesCompleted: number;
  onInFlight: () => void;
  onAtRisk: () => void;
  onBreached: () => void;
  onStuck: () => void;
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

export const OverviewTiles: React.FC<OverviewTilesProps> = ({
  kpis, slaPct, milestonesCompleted, onInFlight, onAtRisk, onBreached, onStuck, onNotStarted, onFallouts,
}) => {
  const k = kpis;
  const n = (c?: OrderItemCount) => (c?.orders ?? 0).toLocaleString();
  const extra: React.ReactNode[] = [];
  if ((k?.notStarted.orders ?? 0) > 0) {
    extra.push(
      <Tile key="ns" label="No milestone started" value={n(k?.notStarted)} detail={`orders · ${itemsLine(k?.notStarted)}`}
        icon={<PauseCircle className={ic} />} tone="warn" onClick={onNotStarted}
        title="Arrived over 30 minutes ago and nothing has started yet" />,
    );
  }
  for (const r of k?.rules ?? []) {
    extra.push(
      <Tile key={r.ruleId} label={r.name} value={r.total.toLocaleString()} detail="matching your rule"
        icon={<Siren className={ic} />} tone={r.severity === 'HIGH' ? 'bad' : 'warn'}
        title="A custom order rule (Admin → Anomaly rules)" />,
    );
  }
  return (
    <div className="grid grid-cols-2 lg:grid-cols-3 xl:grid-cols-6 gap-4" data-testid="overview-tiles">
      <Tile label="In flight" value={n(k?.inFlight)} detail={`orders · ${itemsLine(k?.inFlight)}`}
        icon={<Layers className={ic} />} tone="neutral" onClick={onInFlight} title="Orders not yet completed or cancelled" />
      <Tile label="At risk" value={n(k?.atRisk)} detail={`orders · ${itemsLine(k?.atRisk)}`}
        icon={<AlertTriangle className={ic} />} tone={(k?.atRisk.orders ?? 0) > 0 ? 'warn' : 'neutral'} onClick={onAtRisk}
        title="A milestone passed its warning or jeopardy time, not yet its breach deadline" />
      <Tile label="Breached, still open" value={n(k?.breachedOpen)}
        detail={`orders · ${(k?.breachedMilestones ?? 0).toLocaleString()} milestone${k?.breachedMilestones === 1 ? '' : 's'}`}
        icon={<AlertOctagon className={ic} />} tone={(k?.breachedOpen.orders ?? 0) > 0 ? 'bad' : 'neutral'} onClick={onBreached}
        title="A milestone passed its breach deadline and is still running" />
      <Tile label="Stuck" value={n(k?.stuck)} detail={`orders · ${itemsLine(k?.stuck)}`}
        icon={<Hourglass className={ic} />} tone={(k?.stuck.orders ?? 0) > 0 ? 'bad' : 'neutral'} onClick={onStuck}
        title="Overdue by half its SLA again with no event since" />
      <Tile label="In fallout" value={n(k?.inFallout)}
        detail={`orders · ${(k?.openFallouts ?? 0).toLocaleString()} open fallout${k?.openFallouts === 1 ? '' : 's'}`}
        icon={<ShieldAlert className={ic} />} tone={(k?.inFallout.orders ?? 0) > 0 ? 'bad' : 'neutral'} onClick={onFallouts}
        title="Orders with an open fallout; opens the work queues" />
      <Tile label="SLA attainment" value={slaPct} detail={`${milestonesCompleted.toLocaleString()} milestones completed`}
        icon={<CheckCircle2 className={ic} />} tone="good" title="Milestones completed within their SLA in the selected period" />
      {extra}
    </div>
  );
};
