import type { PackPoint } from '../api';

const CJK_UNIFIED = /[\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff]/g;
const LATIN_WORD_RUN = /[A-Za-z0-9]+(?:'[A-Za-z0-9]+)?/g;

export function estimateTextWordCount(text: string | null | undefined): number {
  if (!text) return 0;
  const cjkCount = text.match(CJK_UNIFIED)?.length ?? 0;
  const latinCount = text.match(LATIN_WORD_RUN)?.length ?? 0;
  return cjkCount + latinCount;
}

export function estimatePointWordCount(point: Pick<PackPoint, 'pointName' | 'conclusion'>): number {
  return estimateTextWordCount(point.pointName) + estimateTextWordCount(point.conclusion);
}

export function estimateReadingMinutes(wordCount: number, wordsPerMinute = 350): number {
  return wordCount > 0 ? Math.max(1, Math.ceil(wordCount / wordsPerMinute)) : 0;
}

export function formatReadingTime(minutes: number): string {
  return minutes <= 0 ? '0 分钟' : `约 ${minutes} 分钟`;
}

export interface PointsProgressSummary {
  total: number;
  mastered: number;
  percent: number;
  wordCount: number;
  totalMinutes: number;
  remainingMinutes: number;
}

export function summarizePointsProgress(
  points: readonly PackPoint[],
  masteredIds: ReadonlySet<number>,
): PointsProgressSummary {
  let mastered = 0;
  let wordCount = 0;
  let remainingWordCount = 0;
  for (const point of points) {
    const words = estimatePointWordCount(point);
    wordCount += words;
    if (masteredIds.has(point.id)) mastered += 1;
    else remainingWordCount += words;
  }
  const total = points.length;
  const percent = total > 0 ? Math.round((mastered / total) * 100) : 0;
  return {
    total,
    mastered,
    percent,
    wordCount,
    totalMinutes: estimateReadingMinutes(wordCount),
    remainingMinutes: estimateReadingMinutes(remainingWordCount),
  };
}
