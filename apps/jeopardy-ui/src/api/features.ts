/**
 * What the console build serves (from /api/v1/auth/me `features`, spec 005 FR-041). Screens of later batches check
 * this and show "coming in the next release" instead of calling endpoints that don't exist yet.
 */
let enabled: Set<string> | null = null;

export function setFeatures(list: string[] | undefined | null): void {
  enabled = list ? new Set(list) : null;
}

/** True when the feature is served. Before /auth/me answered (or with an old API), everything counts as enabled. */
export function hasFeature(name: string): boolean {
  return enabled === null || enabled.has(name);
}
