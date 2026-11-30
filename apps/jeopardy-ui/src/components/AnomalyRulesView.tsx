import React, { useCallback, useEffect, useState } from 'react';
import { Loader2, Play, Plus, Save, Trash2 } from 'lucide-react';
import { deleteAnomalyRule, listAnomalyRules, runAnomalyScan, saveAnomalyRule } from '../api/client';
import type { AnomalyRuleDto } from '../api/types';

const PARAM_LABELS: Record<string, string> = {
  graceFactor: 'Silent after breach + SLA ×',
  afterMinutes: 'After (minutes)',
  lookbackHours: 'Look back (hours)',
  windowMinutes: 'Window (minutes)',
  olderThanMinutes: 'Older than (minutes)',
};

const FILTER_LABELS: Record<string, string> = {
  orderType: 'Order type',
  itemType: 'Item type',
  entityLevel: 'Level (ORDER / ORDER_ITEM)',
  status: 'Status',
  severity: 'Severity',
  milestoneTemplateId: 'Milestone template',
  milestoneStatus: 'Milestone status',
  slaOutcome: 'SLA outcome (BREACHED_OPEN / COMPLETED_LATE)',
  errorCode: 'Error code',
  attributeKey: 'Attribute name',
  attributeValue: 'Attribute value',
  hasActiveFallout: 'In fallout (true/false)',
  olderThanMinutes: 'First seen over (minutes)',
};

const num = (v: string): number | null => (v.trim() === '' ? null : Number(v));
const inputCls =
  'w-full rounded-lg border border-[#DDE3EA] dark:border-[#3C4043] bg-white dark:bg-[#131314] px-2 py-1 text-xs';

const RuleRow: React.FC<{ rule: AnomalyRuleDto; onSaved: () => void }> = ({ rule, onSaved }) => {
  const [draft, setDraft] = useState(rule);
  const [busy, setBusy] = useState(false);
  const [msg, setMsg] = useState<string | null>(null);
  const dirty = JSON.stringify(draft) !== JSON.stringify(rule);

  const save = async () => {
    setBusy(true);
    setMsg(null);
    try {
      await saveAnomalyRule(draft);
      onSaved();
    } catch (e) {
      setMsg(e instanceof Error ? e.message : 'Save failed');
    } finally {
      setBusy(false);
    }
  };
  const remove = async () => {
    if (!window.confirm(`Delete the rule "${rule.name}"?`)) return;
    setBusy(true);
    try {
      await deleteAnomalyRule(rule.ruleId);
      onSaved();
    } catch (e) {
      setMsg(e instanceof Error ? e.message : 'Delete failed');
      setBusy(false);
    }
  };

  return (
    <tr className="align-top border-t border-[#EEF1F5] dark:border-[#2A2C2E]">
      <td className="py-3 pr-3">
        <label className="flex items-center gap-2 text-sm font-medium">
          <input
            type="checkbox"
            checked={draft.enabled}
            onChange={(e) => setDraft({ ...draft, enabled: e.target.checked })}
            aria-label={`Enable ${rule.name}`}
          />
          {rule.builtIn ? rule.name : (
            <input className={inputCls} value={draft.name} onChange={(e) => setDraft({ ...draft, name: e.target.value })} />
          )}
        </label>
        <div className="mt-1 ml-6 text-[11px] text-[#5F6368] dark:text-[#9AA0A6]">
          {rule.builtIn ? rule.kind.replaceAll('_', ' ').toLowerCase() : 'custom count'} · changed by {rule.updatedBy ?? 'system'}
        </div>
        {!rule.builtIn && (
          <div className="mt-1 ml-6 text-[11px] font-mono text-[#444746] dark:text-[#C4C7C5]">
            {Object.entries(rule.filter).map(([k, v]) => `${k}=${String(v)}`).join(' · ')}
          </div>
        )}
      </td>
      <td className="py-3 pr-3 w-24">
        <input className={inputCls} type="number" min={0} aria-label="Warning at"
          value={draft.warnAt ?? ''} onChange={(e) => setDraft({ ...draft, warnAt: num(e.target.value) })} />
      </td>
      <td className="py-3 pr-3 w-24">
        <input className={inputCls} type="number" min={0} aria-label="High at (pages Teams)"
          value={draft.highAt ?? ''} onChange={(e) => setDraft({ ...draft, highAt: num(e.target.value) })} />
      </td>
      <td className="py-3 pr-3">
        <div className="grid gap-1">
          {Object.entries(draft.params).map(([k, v]) => (
            <label key={k} className="flex items-center gap-2 text-[11px] text-[#444746] dark:text-[#C4C7C5]">
              <span className="w-40 shrink-0">{PARAM_LABELS[k] ?? k}</span>
              <input className={inputCls} type="number" min={0} step="any" value={v}
                onChange={(e) => setDraft({ ...draft, params: { ...draft.params, [k]: Number(e.target.value) } })} />
            </label>
          ))}
        </div>
      </td>
      <td className="py-3 text-right whitespace-nowrap">
        <button type="button" disabled={!dirty || busy} onClick={() => void save()}
          className="inline-flex items-center gap-1 rounded-full bg-[#1A73E8] px-3 py-1 text-xs font-semibold text-white disabled:opacity-40">
          {busy ? <Loader2 className="w-3.5 h-3.5 animate-spin" /> : <Save className="w-3.5 h-3.5" />} Save
        </button>
        {!rule.builtIn && (
          <button type="button" disabled={busy} onClick={() => void remove()} aria-label={`Delete ${rule.name}`}
            className="ml-1 inline-flex items-center rounded-full p-1.5 text-[#C5221F] hover:bg-[#FCE8E6] dark:hover:bg-[#3C1919]">
            <Trash2 className="w-3.5 h-3.5" />
          </button>
        )}
        {msg && <div role="alert" className="mt-1 text-[11px] text-[#C5221F] dark:text-[#F28B82] whitespace-normal">{msg}</div>}
      </td>
    </tr>
  );
};

const NewRule: React.FC<{ fields: string[]; onSaved: () => void }> = ({ fields, onSaved }) => {
  const [ruleId, setRuleId] = useState('');
  const [name, setName] = useState('');
  const [warnAt, setWarnAt] = useState('1');
  const [highAt, setHighAt] = useState('');
  const [filter, setFilter] = useState<Record<string, string>>({});
  const [msg, setMsg] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const create = async () => {
    setBusy(true);
    setMsg(null);
    const f: Record<string, string | number | boolean> = {};
    for (const [k, v] of Object.entries(filter)) {
      if (!v.trim()) continue;
      f[k] = k === 'olderThanMinutes' ? Number(v) : k === 'hasActiveFallout' ? v.trim() === 'true' : v.trim();
    }
    try {
      await saveAnomalyRule({ ruleId: ruleId.trim(), kind: 'CUSTOM_COUNT', name, enabled: true, warnAt: num(warnAt), highAt: num(highAt), params: {}, filter: f });
      setRuleId(''); setName(''); setFilter({}); setHighAt('');
      onSaved();
    } catch (e) {
      setMsg(e instanceof Error ? e.message : 'Could not add the rule');
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="rounded-2xl border border-dashed border-[#DDE3EA] dark:border-[#3C4043] p-4">
      <h3 className="text-sm font-semibold">Add a rule</h3>
      <p className="mt-0.5 text-xs text-[#5F6368] dark:text-[#9AA0A6]">
        Counts open orders or items matching the filter; WARN and HIGH are counts. HIGH pages Teams once.
      </p>
      <div className="mt-3 grid grid-cols-1 sm:grid-cols-4 gap-2">
        <input className={inputCls} placeholder="rule-id (lowercase, dashes)" value={ruleId} onChange={(e) => setRuleId(e.target.value)} aria-label="Rule id" />
        <input className={`${inputCls} sm:col-span-3`} placeholder="Name, e.g. Port-ins waiting on donor carrier" value={name} onChange={(e) => setName(e.target.value)} aria-label="Rule name" />
        {fields.map((k) => (
          <input key={k} className={inputCls} placeholder={FILTER_LABELS[k] ?? k} aria-label={FILTER_LABELS[k] ?? k}
            value={filter[k] ?? ''} onChange={(e) => setFilter({ ...filter, [k]: e.target.value })} />
        ))}
        <input className={inputCls} type="number" min={0} placeholder="Warning at" value={warnAt} onChange={(e) => setWarnAt(e.target.value)} aria-label="Warning at" />
        <input className={inputCls} type="number" min={0} placeholder="High at (pages Teams)" value={highAt} onChange={(e) => setHighAt(e.target.value)} aria-label="High at" />
      </div>
      <div className="mt-3 flex items-center gap-3">
        <button type="button" disabled={busy || !ruleId.trim()} onClick={() => void create()}
          className="inline-flex items-center gap-1 rounded-full bg-[#1A73E8] px-4 py-1.5 text-xs font-semibold text-white disabled:opacity-40">
          <Plus className="w-3.5 h-3.5" /> Add rule
        </button>
        {msg && <span role="alert" className="text-xs text-[#C5221F] dark:text-[#F28B82]">{msg}</span>}
      </div>
    </div>
  );
};

/** Admin → Anomaly rules (spec 005, FR-072): thresholds and parameters of every check, and custom count rules. */
export const AnomalyRulesView: React.FC = () => {
  const [rules, setRules] = useState<AnomalyRuleDto[] | null>(null);
  const [fields, setFields] = useState<string[]>([]);
  const [error, setError] = useState<string | null>(null);
  const [scan, setScan] = useState<string | null>(null);

  const load = useCallback(async () => {
    try {
      const r = await listAnomalyRules();
      setRules(r.rules);
      setFields([...r.filterFields].sort());
      setError(null);
    } catch (e) {
      setError(e instanceof Error ? e.message : 'Could not load rules');
    }
  }, []);
  useEffect(() => void load(), [load]);

  const runNow = async () => {
    setScan('Running…');
    try {
      const s = await runAnomalyScan();
      setScan(`${s.firing} firing, ${s.opened} new, ${s.resolved} resolved, ${s.paged} paged${s.errors.length ? `; errors: ${s.errors.join('; ')}` : ''}`);
    } catch (e) {
      setScan(e instanceof Error ? e.message : 'Scan failed');
    }
  };

  return (
    <div className="space-y-5">
      <div className="flex flex-wrap items-end justify-between gap-3">
        <div>
          <h1 className="font-display text-2xl font-bold tracking-tight">Anomaly rules</h1>
          <p className="mt-1 text-sm text-[#5F6368] dark:text-[#9AA0A6]">
            What the Overview (order checks) and System health (pipeline checks) watch. Times are judged against the engine's event time, so a backlog being processed raises nothing. Every change is recorded.
          </p>
        </div>
        <button type="button" onClick={() => void runNow()}
          className="inline-flex items-center gap-1.5 rounded-full border border-[#DDE3EA] dark:border-[#3C4043] px-4 py-1.5 text-xs font-medium hover:bg-[#F0F4F9] dark:hover:bg-[#282A2C]">
          <Play className="w-3.5 h-3.5" /> Check now
        </button>
      </div>
      {scan && <p className="text-xs text-[#444746] dark:text-[#C4C7C5]">{scan}</p>}
      {error && <p role="alert" className="text-sm text-[#C5221F] dark:text-[#F28B82]">{error}</p>}
      {rules === null && !error && <Loader2 className="w-5 h-5 animate-spin text-[#5F6368]" />}
      {rules && (
        <div className="overflow-x-auto rounded-[24px] border border-[#E0E6F0] dark:border-[#333639] bg-white dark:bg-[#1E1F20] p-4">
          <table className="w-full text-left">
            <thead>
              <tr className="text-[11px] uppercase tracking-wide text-[#5F6368] dark:text-[#9AA0A6]">
                <th className="pb-2 pr-3 font-semibold">Rule</th>
                <th className="pb-2 pr-3 font-semibold">Warning at</th>
                <th className="pb-2 pr-3 font-semibold">High at</th>
                <th className="pb-2 pr-3 font-semibold">Settings</th>
                <th className="pb-2" />
              </tr>
            </thead>
            <tbody>
              {rules.map((r) => (
                <RuleRow key={`${r.ruleId}:${r.updatedAt ?? ''}`} rule={r} onSaved={() => void load()} />
              ))}
            </tbody>
          </table>
        </div>
      )}
      {rules && <NewRule fields={fields} onSaved={() => void load()} />}
    </div>
  );
};
