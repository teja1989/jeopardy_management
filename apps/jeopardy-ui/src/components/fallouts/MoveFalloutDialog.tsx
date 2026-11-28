import React, { useEffect, useRef, useState } from 'react';
import { X } from 'lucide-react';
import { ApiError, clearFalloutMove, getActiveFalloutTeams, moveFallout } from '../../api/client';
import type { FalloutAssignment, FalloutTeam } from '../../api/types';

interface MoveFalloutDialogProps {
  falloutId: string;
  entityKey: string;
  currentTeam: string | null;
  /** True when the current owner was set by hand; offers "Return to routing rules". */
  movedByHand: boolean;
  onClose: () => void;
  onMoved: (assignment: FalloutAssignment) => void;
}

const MIN_REASON = 3;

/** Moves one open fallout to another team (signed-in admin/operator). A reason is required and audited. */
export const MoveFalloutDialog: React.FC<MoveFalloutDialogProps> = ({
  falloutId,
  entityKey,
  currentTeam,
  movedByHand,
  onClose,
  onMoved,
}) => {
  const [teams, setTeams] = useState<FalloutTeam[] | null>(null);
  const [teamId, setTeamId] = useState('');
  const [reason, setReason] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const firstField = useRef<HTMLSelectElement>(null);

  useEffect(() => {
    getActiveFalloutTeams()
      .then((all) => {
        const options = all.filter((t) => t.teamId !== currentTeam);
        setTeams(options);
        setTeamId(options[0]?.teamId ?? '');
      })
      .catch(() => setTeams([]));
  }, [currentTeam]);

  useEffect(() => {
    firstField.current?.focus();
    const onKey = (e: KeyboardEvent) => e.key === 'Escape' && onClose();
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [onClose, teams]);

  const submit = async (fn: () => Promise<FalloutAssignment>) => {
    setBusy(true);
    setError(null);
    try {
      onMoved(await fn());
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) setError('Sign in to move fallouts.');
      else if (e instanceof ApiError && e.status === 403) setError('Your account cannot move fallouts.');
      else setError(e instanceof Error ? e.message : 'Move failed');
    } finally {
      setBusy(false);
    }
  };

  const reasonOk = reason.trim().length >= MIN_REASON;

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/40 p-4" onClick={onClose}>
      <div
        role="dialog"
        aria-modal="true"
        aria-labelledby="move-fallout-title"
        className="w-full max-w-md rounded-2xl bg-white dark:bg-[#1E1F20] p-5 shadow-xl space-y-4"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-start justify-between gap-3">
          <div>
            <h2 id="move-fallout-title" className="text-base font-bold text-[#1F1F1F] dark:text-white">
              Move to another team
            </h2>
            <p className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">
              {falloutId} on {entityKey}
            </p>
          </div>
          <button type="button" onClick={onClose} aria-label="Close" className="rounded-full p-1 hover:bg-black/5">
            <X className="w-4 h-4" aria-hidden="true" />
          </button>
        </div>

        {teams === null ? (
          <div className="h-20 animate-pulse rounded-xl bg-[#F1F3F4] dark:bg-[#282A2C]" />
        ) : teams.length === 0 ? (
          <p className="text-sm text-[#5F6368] dark:text-[#9AA0A6]">No other active teams. An admin can add teams under Fallout routing.</p>
        ) : (
          <form
            className="space-y-3"
            onSubmit={(e) => {
              e.preventDefault();
              if (reasonOk && teamId) void submit(() => moveFallout(falloutId, teamId, reason.trim()));
            }}
          >
            <label className="block text-xs font-semibold text-[#3C4043] dark:text-[#C4C7C5] space-y-1">
              <span>Team</span>
              <select
                ref={firstField}
                value={teamId}
                onChange={(e) => setTeamId(e.target.value)}
                className="w-full rounded-xl border border-[#DADCE0] dark:border-[#444746] bg-white dark:bg-[#131314] px-3 py-2 text-sm"
              >
                {teams.map((t) => (
                  <option key={t.teamId} value={t.teamId}>
                    {t.displayName}
                    {t.description ? ` (${t.description.slice(0, 60)})` : ''}
                  </option>
                ))}
              </select>
            </label>
            <label className="block text-xs font-semibold text-[#3C4043] dark:text-[#C4C7C5] space-y-1">
              <span>Why (kept in the fallout's history)</span>
              <textarea
                required
                minLength={MIN_REASON}
                maxLength={500}
                rows={3}
                value={reason}
                onChange={(e) => setReason(e.target.value)}
                placeholder="e.g. Partner confirmed the outage is on their side"
                className="w-full rounded-xl border border-[#DADCE0] dark:border-[#444746] bg-white dark:bg-[#131314] px-3 py-2 text-sm"
              />
            </label>
            <p className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">Moved by hand, it stays with that team even if routing rules change.</p>
            {error && (
              <p role="alert" className="text-xs font-semibold text-[#C5221F] dark:text-[#F28B82]">
                {error}
              </p>
            )}
            <div className="flex flex-wrap items-center gap-2">
              <button
                type="submit"
                disabled={busy || !reasonOk || !teamId}
                className="rounded-full bg-[#1A73E8] hover:bg-[#1967D2] px-4 py-2 text-xs font-semibold text-white disabled:opacity-50"
              >
                Move fallout
              </button>
              {movedByHand && (
                <button
                  type="button"
                  disabled={busy || !reasonOk}
                  title={reasonOk ? undefined : 'Add a reason first'}
                  onClick={() => void submit(() => clearFalloutMove(falloutId, reason.trim()))}
                  className="rounded-full border border-[#DADCE0] dark:border-[#444746] px-3 py-2 text-xs font-semibold text-[#3C4043] dark:text-[#C4C7C5] disabled:opacity-50"
                >
                  Return to routing rules
                </button>
              )}
            </div>
          </form>
        )}
      </div>
    </div>
  );
};
