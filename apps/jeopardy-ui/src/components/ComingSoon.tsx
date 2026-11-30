import React from 'react';
import { Clock } from 'lucide-react';

/** Placeholder for screens delivered in the next console release (spec 005, batch B). */
export const ComingSoon: React.FC<{ title: string; detail?: string }> = ({ title, detail }) => (
  <div className="rounded-[24px] border border-[#E0E6F0] dark:border-[#333639] bg-white dark:bg-[#1E1F20] px-6 py-16 text-center">
    <div className="mx-auto mb-3 w-10 h-10 rounded-full bg-[#E8F0FE] dark:bg-[#004A77] flex items-center justify-center">
      <Clock className="w-5 h-5 text-[#1A73E8] dark:text-[#8AB4F8]" />
    </div>
    <h2 className="font-display text-lg font-bold text-[#1F1F1F] dark:text-white">{title}</h2>
    <p className="mt-1 text-sm text-[#5F6368] dark:text-[#9AA0A6]">
      {detail ?? 'Coming in the next release of the console.'}
    </p>
  </div>
);
