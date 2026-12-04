export interface RecentRun {
  runId: string;
  title: string;
  updatedAt: number;
}

const historyLimit = 20;
const recentRunsKey = (userId: number) => `sujistudy.recent-runs.${userId}`;

function isRecentRun(value: unknown): value is RecentRun {
  if (!value || typeof value !== 'object') return false;
  const { runId, title, updatedAt } = value as Partial<RecentRun>;
  return typeof runId === 'string' && runId.trim() !== '' && typeof title === 'string'
    && typeof updatedAt === 'number' && updatedAt >= 0 && updatedAt <= 8.64e15;
}

export function readRecentRuns(userId: number): RecentRun[] {
  try {
    const data: unknown = JSON.parse(localStorage.getItem(recentRunsKey(userId)) ?? '[]');
    if (!Array.isArray(data)) return [];
    const items = data.filter(isRecentRun).sort((a, b) => b.updatedAt - a.updatedAt);
    const seen = new Set<string>();
    return items.filter(({ runId }) => {
      if (seen.has(runId)) return false;
      seen.add(runId);
      return true;
    }).slice(0, historyLimit);
  } catch {
    return [];
  }
}

function saveRecentRuns(userId: number, items: RecentRun[]) {
  try {
    localStorage.setItem(recentRunsKey(userId), JSON.stringify(items));
  } catch {
    // The active review note remains available when storage is blocked or full.
  }
  return items;
}

export function rememberRun(userId: number, runId: string, title: string, updatedAt = Date.now()) {
  const others = readRecentRuns(userId).filter((item) => item.runId !== runId);
  return saveRecentRuns(userId, [{ runId, title, updatedAt }, ...others].slice(0, historyLimit));
}

export function removeRecentRun(userId: number, runId: string) {
  return saveRecentRuns(userId, readRecentRuns(userId).filter((item) => item.runId !== runId));
}

export function readRunId(search = window.location.search) {
  return new URLSearchParams(search).get('runId')?.trim() || null;
}

export function writeRunId(runId: string | null, mode: 'push' | 'replace' = 'push') {
  const url = new URL(window.location.href);
  const current = url.searchParams.getAll('runId');
  if (runId === null && current.length === 0) return;
  if (current.length === 1 && current[0] === runId) return;
  if (runId === null) url.searchParams.delete('runId');
  else url.searchParams.set('runId', runId);
  if (mode === 'replace') window.history.replaceState(window.history.state, '', url);
  else window.history.pushState(window.history.state, '', url);
}
