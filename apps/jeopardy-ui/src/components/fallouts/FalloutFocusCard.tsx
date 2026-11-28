import React, { useEffect, useState } from 'react';
import { AlertTriangle, ArrowDown, ArrowRightLeft, Copy, Repeat, ShieldAlert, X } from 'lucide-react';
import { getFalloutAssignment, getFalloutWorkQueue } from '../../api/client';
import type { FalloutAssignment, FalloutAssignmentSource, FalloutWorkItem } from '../../api/types';
import { MoveFalloutDialog } from './MoveFalloutDialog';
import { formatDurationMs } from '../../utils/format';

/**
 * Pinned at the top of the order page when the user arrived from a fallout: the one thing they came to act on,
 * before anything else on the page. Everything else (journey, steps, full fallout history) stays below.
 */

function pretty(code: string | null | undefined): string {
  if (!code) return '—';
  return code
    .toLowerCase()
    .split('_')
    .map((w) => (w ? w[0].toUpperCase() + w.slice(1) : w))
    .join(' ');
}

function ownerSourceText(source: FalloutAssignmentSource | undefined, item: FalloutWorkItem): string {
  switch (source) {
    case 'MANUAL':
      return 'Moved here by hand';
    case 'RULE':
      return 'Routed by milestone rule';
    case 'FROZEN':
      return 'Owner when it was resolved';
    case 'EVENT':
      return item.source === 'DOMAIN_EXCEPTION' ? 'Queue from the domain event' : 'Queue set by Fallout BPMN';
    default:
      return 'No team yet';
  }
}

interface FalloutFocusCardProps {
  falloutId: string;
  onDismiss: () => void;
  onShowHistory: () => void;
  /** Signed-in admin/operator: may move the fallout to another team. */
  canMove?: boolean;
}

export const FalloutFocusCard: React.FC<FalloutFocusCardProps> = ({ falloutId, onDismiss, onShowHistory, canMove = false }) => {
  const [item, setItem] = useState<FalloutWorkItem | null>(null);
  const [assignment, setAssignment] = useState<FalloutAssignment | null>(null);
  const [moving, setMoving] = useState(false);
  const [reloadKey, setReloadKey] = useState(0);
  const [state, setState] = useState<'loading' | 'ready' | 'missing'>('loading');
  const [copied, setCopied] = useState(false);

  useEffect(() => {
    let cancelled = false;
    setState('loading');
    getFalloutWorkQueue({ status: 'ALL', q: falloutId, limit: 10 })
      .then((res) => {
        if (cancelled) return;
        const found = res.items.find((i) => i.falloutId === falloutId) ?? null;
        setItem(found);
        setState(found ? 'ready' : 'missing');
      })
      .catch(() => !cancelled && setState('missing'));
    getFalloutAssignment(falloutId)
      .then((a) => !cancelled && setAssignment(a))
      .catch(() => !cancelled && setAssignment(null));
    return () => {
      cancelled = true;
    };
  }, [falloutId, reloadKey]);

  if (state === 'loading') {
    return <div className="h-28 rounded-2xl border border-[#F6AEA9] bg-[#FCE8E6]/40 animate-pulse" aria-busy="true" aria-label="Loading fallout" />;
  }
  if (state === 'missing' || !item) {
    return null;
  }

  const open = item.falloutStatus !== 'RESOLVED' && item.falloutStatus !== 'CANCELLED';
  const start = item.openedAt ? Date.parse(item.openedAt) : NaN;
  const end = item.resolvedAt ? Date.parse(item.resolvedAt) : Date.now();
  const age = Number.isFinite(start) ? Math.max(0, end - start) : null;
  const summary = [
    `Fallout ${item.falloutId} on ${item.entityKey}${item.anchorOrderId && item.anchorOrderId !== item.entityKey ? ` (companion of ${item.anchorOrderId})` : ''}`,
    `${item.errorCode ?? 'UNCLASSIFIED'} at ${item.milestoneName ?? pretty(item.templateId)}`,
    `${open ? 'Open' : 'Resolved'}${age !== null ? ` ${formatDurationMs(age)}` : ''} · team ${item.assignedQueueName ?? pretty(item.assignedQueue)}`,
    item.repeat ? `Repeat #${item.occurrenceCount}${item.previousFalloutId ? ` (after ${item.previousFalloutId})` : ''}` : null,
    item.incidentId ? `Part of incident ${item.incidentId}${item.incidentTitle ? `: ${item.incidentTitle}` : ''}` : null,
  ]
    .filter(Boolean)
    .join('\n');

  return (
    <section
      aria-label={`Fallout ${item.falloutId}`}
      className={`rounded-2xl border-2 p-5 space-y-3 ${
        open ? 'border-[#D93025]/50 bg-[#FCE8E6]/50 dark:bg-[#3C1919]/40' : 'border-[#1E8E3E]/30 bg-[#E6F4EA]/50 dark:bg-[#132E1C]/40'
      }`}
    >
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div className="flex items-start gap-3 min-w-0">
          <ShieldAlert className={`w-5 h-5 mt-0.5 shrink-0 ${open ? 'text-[#C5221F]' : 'text-[#137333]'}`} aria-hidden="true" />
          <div className="min-w-0">
            <div className="text-xs font-semibold uppercase tracking-wide text-[#5F6368] dark:text-[#9AA0A6]">
              Fallout {item.falloutId}
            </div>
            <h3 className="text-base font-bold text-[#1F1F1F] dark:text-white">
              {open ? 'Blocked' : 'Resolved'}
              {age !== null ? (open ? ` for ${formatDurationMs(age)}` : ` after ${formatDurationMs(age)}`) : ''} at{' '}
              {item.milestoneName ?? pretty(item.templateId)}
            </h3>
          </div>
        </div>
        <button type="button" onClick={onDismiss} aria-label="Hide fallout summary" className="rounded-full p-1 hover:bg-black/5">
          <X className="w-4 h-4" aria-hidden="true" />
        </button>
      </div>

      <dl className="grid grid-cols-1 sm:grid-cols-3 gap-x-6 gap-y-2 text-sm">
        <div>
          <dt className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">Error</dt>
          <dd className="font-mono font-semibold text-[#C5221F] dark:text-[#F28B82]">{item.errorCode ?? 'UNCLASSIFIED'}</dd>
          {item.message && <dd className="text-xs text-[#3C4043] dark:text-[#C4C7C5]">{item.message}</dd>}
        </div>
        <div>
          <dt className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">Owner</dt>
          <dd className="font-semibold text-[#1F1F1F] dark:text-white">
            {assignment?.teamName ?? item.assignedQueueName ?? pretty(assignment?.teamId ?? item.assignedQueue)}
          </dd>
          <dd className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">
            {ownerSourceText(assignment?.source ?? item.assignmentSource, item)}
            {assignment?.source === 'MANUAL' && assignment.history[0]?.source === 'MANUAL'
              ? ` by ${assignment.history[0].actor}: “${assignment.history[0].reason ?? ''}”`
              : ''}
          </dd>
          <dd className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">
            {item.source === 'DOMAIN_EXCEPTION' ? 'Detected from a domain event' : 'Raised by Fallout BPMN'}
          </dd>
        </div>
        <div className="space-y-1">
          <dt className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">Context</dt>
          {item.repeat ? (
            <dd className="inline-flex items-center gap-1 text-xs font-semibold text-[#7627BB] dark:text-[#D7AEFB]">
              <Repeat className="w-3 h-3" aria-hidden="true" /> Repeat #{item.occurrenceCount}
              {item.previousFalloutId ? `: came back after ${item.previousFalloutId} was resolved` : ''}
            </dd>
          ) : (
            <dd className="text-xs text-[#5F6368] dark:text-[#9AA0A6]">First occurrence on this order</dd>
          )}
          {item.incidentId && (
            <dd className="flex items-center gap-1 text-xs font-semibold text-[#C5221F] dark:text-[#F28B82]">
              <AlertTriangle className="w-3 h-3" aria-hidden="true" /> Part of incident {item.incidentId}
              {item.incidentTitle ? `: ${item.incidentTitle}` : ''}
            </dd>
          )}
        </div>
      </dl>

      <div className="flex flex-wrap items-center gap-3 pt-1">
        <button
          type="button"
          onClick={onShowHistory}
          className="inline-flex items-center gap-1 text-xs font-semibold text-[#1967D2] dark:text-[#8AB4F8] hover:underline"
        >
          <ArrowDown className="w-3.5 h-3.5" aria-hidden="true" /> Full fallout history
        </button>
        {canMove && open && (
          <button
            type="button"
            onClick={() => setMoving(true)}
            className="inline-flex items-center gap-1 text-xs font-semibold text-[#1967D2] dark:text-[#8AB4F8] hover:underline"
          >
            <ArrowRightLeft className="w-3.5 h-3.5" aria-hidden="true" /> Move to another team
          </button>
        )}
        <button
          type="button"
          onClick={() => {
            void navigator.clipboard?.writeText(summary).then(() => {
              setCopied(true);
              window.setTimeout(() => setCopied(false), 1500);
            });
          }}
          className="inline-flex items-center gap-1 text-xs font-semibold text-[#1967D2] dark:text-[#8AB4F8] hover:underline"
        >
          <Copy className="w-3.5 h-3.5" aria-hidden="true" /> {copied ? 'Copied' : 'Copy for ticket'}
        </button>
      </div>

      {assignment && assignment.history.length > 0 && (
        <details className="text-xs text-[#3C4043] dark:text-[#C4C7C5]">
          <summary className="cursor-pointer font-semibold text-[#5F6368] dark:text-[#9AA0A6]">
            Team changes ({assignment.history.length})
          </summary>
          <ol className="mt-2 space-y-1">
            {assignment.history.slice(0, 5).map((h, i) => (
              <li key={`${h.occurredAt}-${i}`}>
                <span className="text-[#5F6368] dark:text-[#9AA0A6]">{new Date(h.occurredAt).toLocaleString()}</span> ·{' '}
                {pretty(h.fromTeam)} → <strong>{pretty(h.toTeam)}</strong> ·{' '}
                {h.source === 'RULE_CHANGE' ? 'routing rule changed' : h.source === 'MANUAL_CLEAR' ? 'returned to rules' : 'moved by hand'} by {h.actor}
                {h.reason && h.source !== 'RULE_CHANGE' ? `: “${h.reason}”` : ''}
              </li>
            ))}
          </ol>
        </details>
      )}

      {moving && (
        <MoveFalloutDialog
          falloutId={item.falloutId}
          entityKey={item.entityKey}
          currentTeam={assignment?.teamId ?? item.assignedQueue}
          movedByHand={(assignment?.source ?? item.assignmentSource) === 'MANUAL'}
          onClose={() => setMoving(false)}
          onMoved={() => {
            setMoving(false);
            setReloadKey((k) => k + 1);
          }}
        />
      )}
    </section>
  );
};
