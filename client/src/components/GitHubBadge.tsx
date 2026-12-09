import { useEffect, useState } from 'react';

/** GitHub 官方标志（Octicons mark-github），与 lucide 图标同尺寸。 */
export function GitHubMark({ size = 16 }: { size?: number }) {
  return <svg viewBox="0 0 16 16" width={size} height={size} fill="currentColor" aria-hidden="true"
    focusable="false">
    <path d="M8 0C3.58 0 0 3.58 0 8c0 3.54 2.29 6.53 5.47 7.59.4.07.55-.17.55-.38 0-.19-.01-.82-.01-1.49-2.01.37-2.53-.49-2.69-.94-.09-.23-.48-.94-.82-1.13-.28-.15-.68-.52-.01-.53.63-.01 1.08.58 1.23.82.72 1.21 1.87.87 2.33.66.07-.52.28-.87.51-1.07-1.78-.2-3.64-.89-3.64-3.95 0-.87.31-1.59.82-2.15-.08-.2-.36-1.02.08-2.12 0 0 .67-.21 2.2.82.64-.18 1.32-.27 2-.27s1.36.09 2 .27c1.53-1.04 2.2-.82 2.2-.82.44 1.1.16 1.92.08 2.12.51.56.82 1.27.82 2.15 0 3.07-1.87 3.75-3.65 3.95.29.25.54.73.54 1.48 0 1.07-.01 1.93-.01 2.2 0 .21.15.46.55.38A8.01 8.01 0 0 0 16 8c0-4.42-3.58-8-8-8Z" />
  </svg>;
}

const cacheKey = 'sujistudy.github.stars';
const cacheTtlMs = 30 * 60 * 1000;

type Cached = { stars: number; at: number };

function readCache(): number | null {
  try {
    const raw = localStorage.getItem(cacheKey);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as Cached;
    if (typeof parsed?.stars !== 'number' || typeof parsed?.at !== 'number') return null;
    return Date.now() - parsed.at < cacheTtlMs ? parsed.stars : null;
  } catch {
    return null;
  }
}

function writeCache(stars: number) {
  try {
    localStorage.setItem(cacheKey, JSON.stringify({ stars, at: Date.now() } satisfies Cached));
  } catch {
    // 存储不可用时只影响缓存，不影响展示。
  }
}

/**
 * 星数只作社交证明，取不到就不显示数字，链接本身始终可用。
 * 30 分钟本地缓存，避开 GitHub 未认证接口每小时 60 次的限制。
 */
export function useGitHubStars(repo: string) {
  const [stars, setStars] = useState<number | null>(() => readCache());
  useEffect(() => {
    if (stars !== null) return;
    const controller = new AbortController();
    async function load() {
      try {
        const response = await fetch(`https://api.github.com/repos/${repo}`, {
          signal: controller.signal,
          headers: { Accept: 'application/vnd.github+json' },
        });
        if (controller.signal.aborted || !response?.ok) return;
        const data = await response.json() as { stargazers_count?: unknown } | null;
        const count = data?.stargazers_count;
        if (typeof count === 'number' && Number.isFinite(count)) {
          setStars(count);
          writeCache(count);
        }
      } catch {
        // 网络、限流或请求被取消时保持无数字状态。
      }
    }
    void load();
    return () => controller.abort();
  }, [repo, stars]);
  return stars;
}

export function formatStars(stars: number) {
  return stars >= 1000 ? `${(stars / 1000).toFixed(1).replace(/\.0$/, '')}k` : String(stars);
}
