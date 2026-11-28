import React from 'react';
import type { JourneyScopeParam } from '../../api/types';

/**
 * Customer orders vs companion orders (ADR-013), identical on every screen: same labels, same order.
 * Customer orders = what customers submitted (and their items); companion orders = what the business created for them.
 */
export const SCOPE_OPTIONS: ReadonlyArray<readonly [JourneyScopeParam, string, string]> = [
  ['CUSTOMER', 'Customer orders', 'Orders customers submitted, and their line items'],
  ['COMPANION', 'Companion orders', 'Orders the business created for customer orders: promos, trade-ins, change orders'],
  ['ALL', 'All', 'Customer and companion orders together'],
];

export function scopeLabel(scope: JourneyScopeParam): string {
  return SCOPE_OPTIONS.find(([v]) => v === scope)?.[1] ?? scope;
}

interface ScopeToggleProps {
  value: JourneyScopeParam;
  onChange: (scope: JourneyScopeParam) => void;
  ariaLabel?: string;
}

export const ScopeToggle: React.FC<ScopeToggleProps> = ({ value, onChange, ariaLabel = 'Which orders to include' }) => (
  <div
    role="radiogroup"
    aria-label={ariaLabel}
    className="inline-flex rounded-full border border-[#E0E6F0] dark:border-[#333639] bg-white dark:bg-[#1E1F20] p-0.5"
  >
    {SCOPE_OPTIONS.map(([v, label, help]) => (
      <button
        key={v}
        type="button"
        role="radio"
        aria-checked={value === v}
        title={help}
        onClick={() => onChange(v)}
        className={`rounded-full px-3 py-1.5 text-xs font-semibold transition ${
          value === v
            ? 'bg-[#D3E3FD] text-[#041E49] dark:bg-[#004A77] dark:text-[#D3E3FD]'
            : 'text-[#444746] hover:bg-[#F0F4F9] dark:text-[#C4C7C5] dark:hover:bg-[#282A2C]'
        }`}
      >
        {label}
      </button>
    ))}
  </div>
);
