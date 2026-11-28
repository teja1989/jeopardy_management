import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { AlertTriangle, CheckCircle2, Pencil, Plus, Route, Trash2, Users, X } from 'lucide-react';
import {
  ApiError,
  createFalloutRule,
  createFalloutTeam,
  deleteFalloutRule,
  getFalloutRouting,
  updateFalloutRule,
  updateFalloutTeam,
} from '../../api/client';
import type { FalloutRoutingOverview, FalloutRoutingRule, FalloutTeam } from '../../api/types';

/**
 * Admin: which team works the fallouts at each milestone.
 * Owner precedence (resolved server-side by fallout_effective_team): moved by hand > milestone + error code rule >
 * milestone rule > the queue carried by the event. Rule changes move open fallouts at once; resolved ones keep history.
 */

const card = 'rounded-[24px] border border-[#E0E6F0] dark:border-[#333639] bg-white dark:bg-[#1E1F20] p-6 shadow-[0_1px_2px_rgba(16,24,40,0.04)]';
const input =
  'w-full rounded-xl border border-[#DADCE0] dark:border-[#444746] bg-white dark:bg-[#131314] px-3 py-2 text-sm text-[#1F1F1F] dark:text-[#E3E3E3] focus:outline-none focus:ring-2 focus:ring-[#1A73E8]/40';
const primaryBtn =
  'inline-flex items-center gap-1.5 rounded-full bg-[#1A73E8] hover:bg-[#1967D2] px-4 py-2 text-xs font-semibold text-white transition disabled:opacity-50';
const ghostBtn =
  'inline-flex items-center gap-1.5 rounded-full border border-[#DADCE0] dark:border-[#444746] px-3 py-1.5 text-xs font-semibold text-[#3C4043] dark:text-[#C4C7C5] hover:bg-[#F1F3F4] dark:hover:bg-[#282A2C] transition disabled:opacity-50';

function message(err: unknown): string {
  if (err instanceof ApiError) return err.message;
  return err instanceof Error ? err.message : 'Something went wrong';
}

function pretty(code: string): string {
  return code
    .toLowerCase()
    .split('_')
    .map((w) => (w ? w[0].toUpperCase() + w.slice(1) : w))
    .join(' ');
}

/** Turns "Partner Ops L2" into PARTNER_OPS_L2 so admins rarely type ids by hand. */
export function suggestTeamId(name: string): string {
  return name
    .toUpperCase()
    .replace(/[^A-Z0-9]+/g, '_')
    .replace(/^_+|_+$/g, '')
    .slice(0, 64);
}

interface RuleDraft {
  ruleId: number | null;
  templateId: string;
  errorCode: string;
  teamId: string;
}

interface TeamDraft {
  existing: boolean;
  teamId: string;
  displayName: string;
  description: string;
}

export const FalloutRoutingView: React.FC = () => {
  const [data, setData] = useState<FalloutRoutingOverview | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [ruleDraft, setRuleDraft] = useState<RuleDraft | null>(null);
  const [teamDraft, setTeamDraft] = useState<TeamDraft | null>(null);
  const [formError, setFormError] = useState<string | null>(null);

  const load = useCallback(async () => {
    try {
      setData(await getFalloutRouting());
      setError(null);
    } catch (e) {
      setError(message(e));
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void load();
  }, [load]);

  const activeTeams = useMemo(() => (data?.teams ?? []).filter((t) => t.active), [data]);
  const stepsOf = useCallback(
    (templateId: string) => data?.milestones.find((m) => m.templateId === templateId)?.journeySteps ?? [],
    [data],
  );
  const milestoneName = useCallback(
    (templateId: string) => data?.milestones.find((m) => m.templateId === templateId)?.milestoneName ?? templateId,
    [data],
  );

  const run = async (fn: () => Promise<string>) => {
    setBusy(true);
    setFormError(null);
    try {
      const msg = await fn();
      setNotice(msg);
      setRuleDraft(null);
      setTeamDraft(null);
      await load();
    } catch (e) {
      setFormError(message(e));
    } finally {
      setBusy(false);
    }
  };

  const movedText = (n: number, teamName?: string) =>
    n === 0 ? 'No open fallouts changed team.' : `${n} open fallout${n === 1 ? '' : 's'} moved${teamName ? ` to ${teamName}` : ''}.`;

  const saveRule = () =>
    ruleDraft &&
    run(async () => {
      const body = { templateId: ruleDraft.templateId, errorCode: ruleDraft.errorCode.trim() || null, teamId: ruleDraft.teamId };
      const res = ruleDraft.ruleId === null ? await createFalloutRule(body) : await updateFalloutRule(ruleDraft.ruleId, body);
      return `Rule saved. ${movedText(res.movedOpenFallouts, res.rule.teamName)}`;
    });

  const removeRule = (rule: FalloutRoutingRule) => {
    const what = `${rule.milestoneName ?? rule.templateId}${rule.errorCode ? ` + ${rule.errorCode}` : ''}`;
    if (!window.confirm(`Delete the rule for ${what}? Its ${rule.openCount} open fallout(s) will follow the next matching rule or the event's queue.`)) return;
    void run(async () => {
      const res = await deleteFalloutRule(rule.ruleId);
      return `Rule deleted. ${movedText(res.movedOpenFallouts)}`;
    });
  };

  const saveTeam = () =>
    teamDraft &&
    run(async () => {
      if (teamDraft.existing) {
        await updateFalloutTeam(teamDraft.teamId, { displayName: teamDraft.displayName, description: teamDraft.description });
        return `Team ${teamDraft.displayName} updated.`;
      }
      await createFalloutTeam({
        teamId: teamDraft.teamId || suggestTeamId(teamDraft.displayName),
        displayName: teamDraft.displayName,
        description: teamDraft.description || null,
        active: true,
      });
      return `Team ${teamDraft.displayName} added. Add a rule to send it work.`;
    });

  const toggleTeam = (team: FalloutTeam) =>
    void run(async () => {
      await updateFalloutTeam(team.teamId, { active: !team.active });
      return team.active ? `${team.displayName} retired.` : `${team.displayName} is active again.`;
    });

  if (loading) {
    return <div className="h-64 rounded-[24px] bg-white/60 dark:bg-[#1E1F20] animate-pulse" aria-busy="true" aria-label="Loading routing" />;
  }

  return (
    <div className="space-y-6 max-w-[1280px]">
      <header className="flex flex-wrap items-end justify-between gap-3">
        <div>
          <h1 className="font-display text-2xl font-bold text-[#1F1F1F] dark:text-white">Fallout routing</h1>
          <p className="mt-1 text-sm text-[#5F6368] dark:text-[#9AA0A6]">
            Choose which team works the fallouts at each milestone. Changes move open fallouts straight away; resolved ones keep their history.
          </p>
        </div>
        <p className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">
          Who owns a fallout: <strong>moved by hand</strong> → <strong>milestone + error code</strong> → <strong>milestone</strong> → queue from the event
        </p>
      </header>

      {error && (
        <div role="alert" className="rounded-2xl border border-[#F6AEA9] bg-[#FCE8E6] dark:bg-[#3C1919] px-5 py-3 text-sm text-[#C5221F] dark:text-[#F28B82]">
          {error}
        </div>
      )}
      {notice && (
        <div role="status" className="flex items-center justify-between gap-3 rounded-2xl border border-[#CEEAD6] bg-[#E6F4EA] dark:bg-[#132E1C] px-5 py-3 text-sm text-[#137333] dark:text-[#81C995]">
          <span className="inline-flex items-center gap-2">
            <CheckCircle2 className="w-4 h-4" aria-hidden="true" /> {notice}
          </span>
          <button type="button" onClick={() => setNotice(null)} aria-label="Dismiss" className="rounded-full p-1 hover:bg-black/5">
            <X className="w-4 h-4" aria-hidden="true" />
          </button>
        </div>
      )}

      {data && data.uncovered.length > 0 && (
        <section className="rounded-[24px] border border-[#FDE293] bg-[#FEF7E0] dark:bg-[#332609] dark:border-[#5C4A12] p-5 space-y-3" aria-label="Milestones without a rule">
          <div className="flex items-center gap-2 text-sm font-semibold text-[#B06000] dark:text-[#FDD663]">
            <AlertTriangle className="w-4 h-4" aria-hidden="true" />
            {data.uncovered.length} milestone{data.uncovered.length === 1 ? ' has' : 's have'} open fallouts with no rule. They follow the queue from the event.
          </div>
          <ul className="flex flex-wrap gap-2">
            {data.uncovered.map((u) => (
              <li key={u.templateId}>
                <button
                  type="button"
                  disabled={activeTeams.length === 0}
                  onClick={() => {
                    setFormError(null);
                    setRuleDraft({ ruleId: null, templateId: u.templateId, errorCode: '', teamId: activeTeams[0]?.teamId ?? '' });
                  }}
                  className="inline-flex items-center gap-2 rounded-full bg-white dark:bg-[#1E1F20] border border-[#FDE293] dark:border-[#5C4A12] px-3 py-1.5 text-xs text-[#3C4043] dark:text-[#E3E3E3] hover:border-[#B06000] disabled:opacity-60"
                  title={`Now in: ${u.currentQueues.map(pretty).join(', ')}`}
                >
                  <strong>{u.milestoneName ?? u.templateId}</strong>
                  <span className="tabular-nums text-[#B06000] dark:text-[#FDD663]">{u.openCount} open</span>
                  <span className="text-[#1967D2] dark:text-[#8AB4F8] font-semibold">Add rule</span>
                </button>
              </li>
            ))}
          </ul>
        </section>
      )}

      {/* Teams */}
      <section className={`${card} space-y-4`} aria-labelledby="teams-heading">
        <div className="flex items-center justify-between gap-3">
          <h2 id="teams-heading" className="inline-flex items-center gap-2 font-display text-base font-bold text-[#1F1F1F] dark:text-white">
            <Users className="w-4 h-4" aria-hidden="true" /> Teams
            <span className="text-xs font-medium text-[#5F6368] dark:text-[#9AA0A6]">{activeTeams.length} active</span>
          </h2>
          <button
            type="button"
            className={primaryBtn}
            onClick={() => {
              setFormError(null);
              setTeamDraft({ existing: false, teamId: '', displayName: '', description: '' });
            }}
          >
            <Plus className="w-3.5 h-3.5" aria-hidden="true" /> Add team
          </button>
        </div>

        {teamDraft && (
          <form
            className="rounded-2xl border border-[#D3E3FD] dark:border-[#004A77] bg-[#F8FAFD] dark:bg-[#131314] p-4 grid grid-cols-1 md:grid-cols-3 gap-3"
            onSubmit={(e) => {
              e.preventDefault();
              void saveTeam();
            }}
          >
            <label className="text-xs font-semibold text-[#3C4043] dark:text-[#C4C7C5] space-y-1">
              <span>Team name</span>
              <input
                className={input}
                required
                maxLength={128}
                value={teamDraft.displayName}
                onChange={(e) => setTeamDraft({ ...teamDraft, displayName: e.target.value })}
                placeholder="e.g. Partner Ops"
              />
            </label>
            <label className="text-xs font-semibold text-[#3C4043] dark:text-[#C4C7C5] space-y-1">
              <span>Team code {teamDraft.existing && '(cannot change)'}</span>
              <input
                className={`${input} font-mono`}
                disabled={teamDraft.existing}
                maxLength={64}
                pattern="[A-Za-z0-9][A-Za-z0-9_]{1,63}"
                value={teamDraft.existing ? teamDraft.teamId : teamDraft.teamId || suggestTeamId(teamDraft.displayName)}
                onChange={(e) => setTeamDraft({ ...teamDraft, teamId: e.target.value.toUpperCase() })}
                placeholder="PARTNER_OPS"
              />
            </label>
            <label className="text-xs font-semibold text-[#3C4043] dark:text-[#C4C7C5] space-y-1 md:col-span-3">
              <span>What this team handles (shown to agents)</span>
              <textarea
                className={input}
                rows={2}
                maxLength={1000}
                value={teamDraft.description}
                onChange={(e) => setTeamDraft({ ...teamDraft, description: e.target.value })}
                placeholder="e.g. Partner API outages and enrollment failures with Assurant"
              />
            </label>
            {formError && <p role="alert" className="md:col-span-3 text-xs font-semibold text-[#C5221F] dark:text-[#F28B82]">{formError}</p>}
            <div className="md:col-span-3 flex gap-2">
              <button type="submit" className={primaryBtn} disabled={busy || !teamDraft.displayName.trim()}>
                {teamDraft.existing ? 'Save team' : 'Add team'}
              </button>
              <button type="button" className={ghostBtn} onClick={() => setTeamDraft(null)}>
                Cancel
              </button>
            </div>
          </form>
        )}

        {(data?.teams ?? []).length === 0 ? (
          <p className="text-sm text-[#5F6368] dark:text-[#9AA0A6]">
            No teams yet. Add your internal teams, then route milestones to them.
          </p>
        ) : (
          <ul className="grid grid-cols-1 sm:grid-cols-2 xl:grid-cols-3 gap-3">
            {data!.teams.map((t) => (
              <li
                key={t.teamId}
                className={`rounded-2xl border p-4 space-y-2 ${
                  t.active ? 'border-[#E0E6F0] dark:border-[#333639]' : 'border-dashed border-[#DADCE0] dark:border-[#444746] opacity-70'
                }`}
              >
                <div className="flex items-start justify-between gap-2">
                  <div className="min-w-0">
                    <div className="font-semibold text-[#1F1F1F] dark:text-white">{t.displayName}</div>
                    <div className="font-mono text-[11px] text-[#5F6368] dark:text-[#9AA0A6]">{t.teamId}</div>
                  </div>
                  {!t.active && (
                    <span className="rounded-full bg-[#F1F3F4] dark:bg-[#282A2C] px-2 py-0.5 text-[11px] font-semibold text-[#5F6368]">Retired</span>
                  )}
                </div>
                {t.description && <p className="text-xs text-[#3C4043] dark:text-[#C4C7C5]">{t.description}</p>}
                <div className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">
                  <strong className="tabular-nums text-[#1F1F1F] dark:text-white">{t.openCount}</strong> open ·{' '}
                  <strong className="tabular-nums text-[#1F1F1F] dark:text-white">{t.ruleCount}</strong> rule{t.ruleCount === 1 ? '' : 's'}
                </div>
                <div className="flex gap-2 pt-1">
                  <button
                    type="button"
                    className={ghostBtn}
                    onClick={() => {
                      setFormError(null);
                      setTeamDraft({ existing: true, teamId: t.teamId, displayName: t.displayName, description: t.description ?? '' });
                    }}
                  >
                    <Pencil className="w-3 h-3" aria-hidden="true" /> Edit
                  </button>
                  <button
                    type="button"
                    className={ghostBtn}
                    disabled={busy || (t.active && t.ruleCount > 0)}
                    title={t.active && t.ruleCount > 0 ? 'Point its rules to another team before retiring it' : undefined}
                    onClick={() => toggleTeam(t)}
                  >
                    {t.active ? 'Retire' : 'Reactivate'}
                  </button>
                </div>
              </li>
            ))}
          </ul>
        )}
      </section>

      {/* Rules */}
      <section className={`${card} space-y-4`} aria-labelledby="rules-heading">
        <div className="flex items-center justify-between gap-3">
          <h2 id="rules-heading" className="inline-flex items-center gap-2 font-display text-base font-bold text-[#1F1F1F] dark:text-white">
            <Route className="w-4 h-4" aria-hidden="true" /> Milestone rules
          </h2>
          <button
            type="button"
            className={primaryBtn}
            disabled={activeTeams.length === 0}
            title={activeTeams.length === 0 ? 'Add a team first' : undefined}
            onClick={() => {
              setFormError(null);
              setRuleDraft({ ruleId: null, templateId: data?.milestones[0]?.templateId ?? '', errorCode: '', teamId: activeTeams[0]?.teamId ?? '' });
            }}
          >
            <Plus className="w-3.5 h-3.5" aria-hidden="true" /> Add rule
          </button>
        </div>

        {ruleDraft && (
          <form
            aria-label={ruleDraft.ruleId === null ? 'New rule' : 'Edit rule'}
            className="rounded-2xl border border-[#D3E3FD] dark:border-[#004A77] bg-[#F8FAFD] dark:bg-[#131314] p-4 grid grid-cols-1 md:grid-cols-3 gap-3"
            onSubmit={(e) => {
              e.preventDefault();
              void saveRule();
            }}
          >
            <label className="text-xs font-semibold text-[#3C4043] dark:text-[#C4C7C5] space-y-1">
              <span>When a fallout happens at</span>
              <select className={input} value={ruleDraft.templateId} onChange={(e) => setRuleDraft({ ...ruleDraft, templateId: e.target.value })}>
                {(data?.milestones ?? []).map((m) => (
                  <option key={m.templateId} value={m.templateId}>
                    {m.milestoneName ?? m.templateId}
                    {m.journeySteps.length > 1 ? ` (${m.journeySteps.length} journey steps)` : ''}
                  </option>
                ))}
              </select>
              {stepsOf(ruleDraft.templateId).length > 0 && (
                <span className="block font-normal text-[11px] text-[#5F6368] dark:text-[#9AA0A6]">
                  Covers {stepsOf(ruleDraft.templateId).slice(0, 3).join(', ')}
                  {stepsOf(ruleDraft.templateId).length > 3 ? ` and ${stepsOf(ruleDraft.templateId).length - 3} more` : ''}
                </span>
              )}
            </label>
            <label className="text-xs font-semibold text-[#3C4043] dark:text-[#C4C7C5] space-y-1">
              <span>With error code (optional)</span>
              <input
                className={`${input} font-mono`}
                list="routing-error-codes"
                maxLength={128}
                pattern="[A-Za-z0-9_.:\-]{1,128}"
                value={ruleDraft.errorCode}
                onChange={(e) => setRuleDraft({ ...ruleDraft, errorCode: e.target.value })}
                placeholder="Any error"
              />
              <datalist id="routing-error-codes">
                {(data?.knownErrorCodes ?? []).map((c) => (
                  <option key={c} value={c} />
                ))}
              </datalist>
            </label>
            <label className="text-xs font-semibold text-[#3C4043] dark:text-[#C4C7C5] space-y-1">
              <span>Send it to</span>
              <select className={input} value={ruleDraft.teamId} onChange={(e) => setRuleDraft({ ...ruleDraft, teamId: e.target.value })}>
                {activeTeams.map((t) => (
                  <option key={t.teamId} value={t.teamId}>
                    {t.displayName}
                  </option>
                ))}
              </select>
            </label>
            {formError && <p role="alert" className="md:col-span-3 text-xs font-semibold text-[#C5221F] dark:text-[#F28B82]">{formError}</p>}
            <div className="md:col-span-3 flex flex-wrap items-center gap-2">
              <button type="submit" className={primaryBtn} disabled={busy || !ruleDraft.templateId || !ruleDraft.teamId}>
                Save rule
              </button>
              <button type="button" className={ghostBtn} onClick={() => setRuleDraft(null)}>
                Cancel
              </button>
              <span className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">Open fallouts that match move to the new team when you save.</span>
            </div>
          </form>
        )}

        {(data?.rules ?? []).length === 0 ? (
          <p className="text-sm text-[#5F6368] dark:text-[#9AA0A6]">No rules yet. Every fallout keeps the queue from its event.</p>
        ) : (
          <div className="overflow-x-auto">
            <table className="w-full text-sm">
              <thead>
                <tr className="text-left text-xs uppercase tracking-wide text-[#5F6368] dark:text-[#9AA0A6] border-b border-[#EEF2F7] dark:border-[#2C2F33]">
                  <th className="py-2 pr-3 font-semibold">Milestone</th>
                  <th className="py-2 pr-3 font-semibold">Error code</th>
                  <th className="py-2 pr-3 font-semibold">Team</th>
                  <th className="py-2 pr-3 font-semibold text-right">Open now</th>
                  <th className="py-2 pr-3 font-semibold">Last changed</th>
                  <th className="py-2 font-semibold sr-only">Actions</th>
                </tr>
              </thead>
              <tbody>
                {data!.rules.map((r) => (
                  <tr key={r.ruleId} className="border-b border-[#EEF2F7] dark:border-[#2C2F33] last:border-0">
                    <td className="py-3 pr-3">
                      <div className="font-semibold text-[#1F1F1F] dark:text-white">{r.milestoneName ?? milestoneName(r.templateId)}</div>
                      {stepsOf(r.templateId).length > 0 && (
                        <div className="text-[11px] text-[#5F6368] dark:text-[#9AA0A6]" title={stepsOf(r.templateId).join('\n')}>
                          {stepsOf(r.templateId).length === 1
                            ? stepsOf(r.templateId)[0]
                            : `${stepsOf(r.templateId).length} journey steps, e.g. ${stepsOf(r.templateId)[0]}`}
                        </div>
                      )}
                    </td>
                    <td className="py-3 pr-3">
                      {r.errorCode ? (
                        <code className="font-mono text-xs text-[#C5221F] dark:text-[#F28B82]">{r.errorCode}</code>
                      ) : (
                        <span className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">Any error</span>
                      )}
                    </td>
                    <td className="py-3 pr-3">{r.teamName}</td>
                    <td className="py-3 pr-3 text-right tabular-nums">{r.openCount}</td>
                    <td className="py-3 pr-3 text-xs text-[#5F6368] dark:text-[#9AA0A6]">
                      {r.updatedBy}
                      {r.updatedAt ? ` · ${new Date(r.updatedAt).toLocaleString()}` : ''}
                    </td>
                    <td className="py-3 text-right whitespace-nowrap">
                      <button
                        type="button"
                        className={ghostBtn}
                        aria-label={`Edit rule for ${r.milestoneName ?? r.templateId}${r.errorCode ? ` and ${r.errorCode}` : ''}`}
                        onClick={() => {
                          setFormError(null);
                          setRuleDraft({ ruleId: r.ruleId, templateId: r.templateId, errorCode: r.errorCode ?? '', teamId: r.teamId });
                        }}
                      >
                        <Pencil className="w-3 h-3" aria-hidden="true" /> Edit
                      </button>{' '}
                      <button
                        type="button"
                        className={ghostBtn}
                        disabled={busy}
                        aria-label={`Delete rule for ${r.milestoneName ?? r.templateId}${r.errorCode ? ` and ${r.errorCode}` : ''}`}
                        onClick={() => removeRule(r)}
                      >
                        <Trash2 className="w-3 h-3" aria-hidden="true" />
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>

      <p className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">
        Not yet applied to: Teams alert routing and the ClickHouse trend charts, which still use the queue from the event.
      </p>
    </div>
  );
};
