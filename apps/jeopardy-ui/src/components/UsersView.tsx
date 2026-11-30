import React, { useEffect, useState } from 'react';
import { AlertCircle, ShieldCheck, Users } from 'lucide-react';
import { getAdminUsers } from '../api/client';
import type { AdminUsersResponse } from '../api/types';

/** Admin → Users (spec 005, FR-005): the SSO settings and everyone who signed in, with their role. */
export const UsersView: React.FC = () => {
  const [data, setData] = useState<AdminUsersResponse | null>(null);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    getAdminUsers()
      .then(setData)
      .catch((e) => setError(e instanceof Error ? e.message : 'Failed to load users'));
  }, []);

  if (error) {
    return (
      <div className="rounded-2xl border border-[#FAD2CF] bg-[#FCE8E6] px-4 py-3 text-xs text-[#C5221F] flex items-center gap-2">
        <AlertCircle className="w-4 h-4" /> {error}
      </div>
    );
  }
  if (!data) {
    return <div className="py-16 text-center text-xs text-[#5F6368]">Loading users...</div>;
  }
  const sso = data.sso;
  return (
    <div className="space-y-5">
      <div className="space-y-1">
        <h1 className="font-display text-2xl font-bold tracking-[-0.02em] text-[#1F1F1F] dark:text-white">Users &amp; sign-in</h1>
        <p className="text-sm text-[#5F6368] dark:text-[#9AA0A6]">
          Roles come from Azure AD app roles. Changing roles in the console comes in a later release.
        </p>
      </div>
      <section className="rounded-[24px] border border-[#E0E6F0] dark:border-[#333639] bg-white dark:bg-[#1E1F20] p-5">
        <h2 className="flex items-center gap-2 text-sm font-semibold text-[#1F1F1F] dark:text-white">
          <ShieldCheck className="w-4 h-4 text-[#1A73E8]" /> Single sign-on
        </h2>
        <dl className="mt-3 grid grid-cols-1 sm:grid-cols-2 gap-x-6 gap-y-2 text-xs">
          <dt className="text-[#5F6368]">Provider</dt>
          <dd className="font-mono">{sso.provider}</dd>
          <dt className="text-[#5F6368]">Tenant ID</dt>
          <dd className="font-mono">{sso.tenantId || '—'}</dd>
          <dt className="text-[#5F6368]">Client ID</dt>
          <dd className="font-mono">{sso.clientId || '—'}</dd>
          <dt className="text-[#5F6368]">Redirect path</dt>
          <dd className="font-mono">{sso.redirectPath}</dd>
          <dt className="text-[#5F6368]">Role mapping</dt>
          <dd className="font-mono">
            READ = {sso.roleMapping.READ}, WRITE = {sso.roleMapping.WRITE}, ADMIN = {sso.roleMapping.ADMIN}
          </dd>
          <dt className="text-[#5F6368]">Signed in without a role</dt>
          <dd className="font-mono">{sso.noRoleMeans}</dd>
          <dt className="text-[#5F6368]">Session length</dt>
          <dd className="font-mono">{sso.sessionHours} h</dd>
        </dl>
      </section>
      <section className="rounded-[24px] border border-[#E0E6F0] dark:border-[#333639] bg-white dark:bg-[#1E1F20] p-5">
        <h2 className="flex items-center gap-2 text-sm font-semibold text-[#1F1F1F] dark:text-white">
          <Users className="w-4 h-4 text-[#1A73E8]" /> Users ({data.users.length})
        </h2>
        <table className="mt-3 w-full text-xs">
          <thead>
            <tr className="text-left text-[#5F6368]">
              <th className="py-1.5 pr-3">Name</th>
              <th className="py-1.5 pr-3">E-mail</th>
              <th className="py-1.5 pr-3">Role</th>
              <th className="py-1.5 pr-3">Azure AD roles</th>
              <th className="py-1.5 pr-3">Last sign-in</th>
              <th className="py-1.5 pr-3">Sign-ins</th>
            </tr>
          </thead>
          <tbody>
            {data.users.map((u) => (
              <tr key={u.subject} className="border-t border-[#EEF2F7] dark:border-[#282A2C]">
                <td className="py-1.5 pr-3">{u.name || '—'}</td>
                <td className="py-1.5 pr-3">{u.email || '—'}</td>
                <td className="py-1.5 pr-3 font-semibold">{u.role}</td>
                <td className="py-1.5 pr-3 font-mono">{u.appRoles.join(', ') || '—'}</td>
                <td className="py-1.5 pr-3">{new Date(u.lastLoginAt).toLocaleString()}</td>
                <td className="py-1.5 pr-3">{u.loginCount}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </section>
    </div>
  );
};
