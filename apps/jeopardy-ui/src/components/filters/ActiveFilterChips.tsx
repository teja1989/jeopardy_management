import React from 'react';
import { X } from 'lucide-react';

export interface ActiveFilter {
  key: string;
  label: string;
  value: string;
  onRemove: () => void;
}

/**
 * One consistent "what am I looking at" row for every screen: each active filter as a removable chip, plus
 * Reset all. Renders nothing when no filter is active, so the default view stays quiet.
 */
export const ActiveFilterChips: React.FC<{ filters: ActiveFilter[]; onReset: () => void }> = ({ filters, onReset }) => {
  if (filters.length === 0) return null;
  return (
    <div className="flex flex-wrap items-center gap-2 text-xs" aria-label="Active filters">
      <span className="text-[#5F6368] dark:text-[#9AA0A6]">Filtered by:</span>
      {filters.map((f) => (
        <span
          key={f.key}
          className="inline-flex items-center gap-1 rounded-full border border-[#C2D7F5] dark:border-[#004A77] bg-[#EEF4FD] dark:bg-[#0B2A44] pl-2.5 pr-1 py-0.5 text-[#041E49] dark:text-[#D3E3FD]"
        >
          <span className="text-[#5F6368] dark:text-[#9AA0A6]">{f.label}:</span>
          <span className="font-semibold">{f.value}</span>
          <button
            type="button"
            onClick={f.onRemove}
            aria-label={`Remove filter ${f.label} ${f.value}`}
            className="rounded-full p-0.5 hover:bg-[#D3E3FD] dark:hover:bg-[#004A77]"
          >
            <X className="w-3 h-3" aria-hidden="true" />
          </button>
        </span>
      ))}
      <button
        type="button"
        onClick={onReset}
        className="font-semibold text-[#1967D2] dark:text-[#8AB4F8] hover:underline"
      >
        Reset all
      </button>
    </div>
  );
};
