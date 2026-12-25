import type { FlashcardProgressItem, PackContrast, PackEvidence, PackPoint, PackView } from '../api';

export interface Flashcard {
  cardKey: string;
  section: string;
  front: string;
  back: string;
  tags: string[];
  kind: 'point' | 'contrast';
}

const MUST_TEST_TAG = '必考';
const PAST_EXAM_TAG = '真题高频';
const CONTRAST_SECTION = '易错辨析';

function conciseSnippet(snippet: string | null | undefined): string {
  const normalized = snippet?.replace(/\s+/g, ' ').trim();
  if (!normalized) return '';
  return normalized.length > 140 ? `${normalized.slice(0, 140)}…` : normalized;
}

function firstEvidenceSnippet(evidences: readonly PackEvidence[]): string {
  for (const evidence of evidences) {
    const snippet = conciseSnippet(evidence.snippet);
    if (snippet) return snippet;
  }
  return '';
}

function buildPointCard(pack: PackView, point: PackPoint, evidences: readonly PackEvidence[]): Flashcard {
  const tags: string[] = [];
  const section = point.section?.trim();
  if (section) tags.push(section);
  if ((pack.emphases ?? []).some((emphasis) => emphasis.pointId === point.id && emphasis.category === 'MUST_TEST')) {
    tags.push(MUST_TEST_TAG);
  }
  if ((point.pastExamHits ?? 0) > 0) tags.push(PAST_EXAM_TAG);

  const snippet = firstEvidenceSnippet(evidences);
  const back = [point.conclusion, snippet].filter((part) => part && part.trim()).join('\n\n');

  return {
    cardKey: `point-${point.id}`,
    section: point.section,
    front: `${point.pointName}\n\n（请回忆该考点的核心结论、条件与常见考法）`,
    back,
    tags,
    kind: 'point',
  };
}

function buildContrastCard(contrast: PackContrast): Flashcard {
  return {
    cardKey: `contrast-${contrast.id}`,
    section: CONTRAST_SECTION,
    front: `易错辨析：${contrast.leftName} vs ${contrast.rightName}`,
    back: `【${contrast.leftName}】${contrast.leftDesc ?? ''}\n\n【${contrast.rightName}】${contrast.rightDesc ?? ''}`,
    tags: [CONTRAST_SECTION],
    kind: 'contrast',
  };
}

export function buildPackFlashcards(pack: PackView): Flashcard[] {
  const pointCards = pack.points.map(({ point, evidences }) => buildPointCard(pack, point, evidences));
  const contrastCards = (pack.contrasts ?? []).map(buildContrastCard);
  return [...pointCards, ...contrastCards];
}

export function isFlashcardDue(progress: FlashcardProgressItem | undefined, nowMs = Date.now()): boolean {
  if (!progress) return true;
  const nextReviewMs = Date.parse(progress.nextReviewAt);
  return !Number.isFinite(nextReviewMs) || nextReviewMs <= nowMs;
}

export function escapeCsvCell(value: string): string {
  return /[",\r\n]/.test(value) ? `"${value.replace(/"/g, '""')}"` : value;
}

function cleanTags(tags: readonly string[]): string[] {
  const seen = new Set<string>();
  const result: string[] = [];
  for (const tag of tags) {
    const clean = tag.trim();
    if (!clean || seen.has(clean)) continue;
    seen.add(clean);
    result.push(clean);
  }
  return result;
}

export function buildAnkiCsv(cards: readonly Flashcard[], packTitle?: string | null): string {
  void packTitle;
  const rows: string[][] = [
    ['正面', '背面', '标签'],
    ...cards.map((card) => [card.front, card.back, cleanTags(card.tags).join(' ')]),
  ];
  return `\uFEFF${rows.map((row) => row.map(escapeCsvCell).join(',')).join('\r\n')}`;
}

export function downloadAnkiCsv(cards: readonly Flashcard[], packTitle?: string | null): void {
  if (typeof document === 'undefined' || typeof URL === 'undefined' || typeof URL.createObjectURL !== 'function') {
    return;
  }
  const csv = buildAnkiCsv(cards, packTitle);
  const blob = new Blob([csv], { type: 'text/csv;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement('a');
  const baseName = (packTitle || 'sujistudy-flashcards').replace(/[\\/:*?"<>|]/g, '_');
  anchor.href = url;
  anchor.download = `${baseName}.csv`;
  anchor.style.display = 'none';
  document.body.appendChild(anchor);
  try {
    anchor.click();
  } finally {
    anchor.remove();
    if (typeof URL.revokeObjectURL === 'function') URL.revokeObjectURL(url);
  }
}
