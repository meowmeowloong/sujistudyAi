import { BookOpen, ClipboardList, FileText, GraduationCap, Presentation, SquarePen, Video } from 'lucide-react';
import type { LucideIcon } from 'lucide-react';
import { ApiError, parseLocator } from '../api';
import type { MaterialType, PackEvidence } from '../api';
import { materialTypes } from './materials';

const icons: Record<MaterialType, LucideIcon> = {
  VIDEO: Video,
  LECTURE_PDF: BookOpen,
  SLIDE: Presentation,
  QUIZ: ClipboardList,
  PAST_EXAM: GraduationCap,
  ASSIGNMENT: SquarePen,
};

export function materialIcon(type: string): LucideIcon {
  if (type === 'LECTURE_PAGE') return icons.LECTURE_PDF;
  if (type === 'VIDEO_ASR' || type === 'VIDEO_OCR') return icons.VIDEO;
  return Object.hasOwn(icons, type) ? icons[type as MaterialType] : FileText;
}

export function groupBy<T, Key>(items: readonly T[], keyOf: (item: T) => Key) {
  const groups = new Map<Key, T[]>();
  for (const item of items) {
    const key = keyOf(item);
    const group = groups.get(key);
    if (group) group.push(item);
    else groups.set(key, [item]);
  }
  return [...groups];
}

export function evTypeLabel({ evType }: Pick<PackEvidence, 'evType'>) {
  if (evType === 'LECTURE_PAGE') return materialTypes.LECTURE_PDF.label;
  if (evType === 'VIDEO_ASR') return '视频语音';
  if (evType === 'VIDEO_OCR') return '视频画面';
  return Object.hasOwn(materialTypes, evType) ? materialTypes[evType as MaterialType].label : evType;
}

export function locatorNumber(value: unknown): number | undefined {
  if (typeof value !== 'number' && (typeof value !== 'string' || !value.trim())) return;
  const number = Number(value);
  if (Number.isSafeInteger(number) && number >= 0) return number;
}

export function formatTime(ms: number) {
  const seconds = Number.isFinite(ms) ? Math.max(0, Math.floor(ms / 1000)) : 0;
  return `${String(Math.floor(seconds / 60)).padStart(2, '0')}:${String(seconds % 60).padStart(2, '0')}`;
}

export function evidenceKind(type: string) {
  if (type === 'LECTURE_PAGE' || type === 'SLIDE') return 'page';
  if (type === 'QUIZ' || type === 'PAST_EXAM' || type === 'ASSIGNMENT') return 'question';
  if (type === 'VIDEO_ASR' || type === 'VIDEO_OCR') return 'video';
  return 'other';
}

export function questionNumber(value: unknown) {
  return typeof value === 'string' || typeof value === 'number' ? String(value) : '';
}

export function readableLocator(evidence: Pick<PackEvidence, 'evType' | 'locatorJson'>) {
  const locator = parseLocator(evidence.locatorJson);
  switch (evidenceKind(evidence.evType)) {
    case 'page': {
      const page = locatorNumber(locator.page) || locatorNumber(locator.slide);
      return page ? `第 ${page} 页` : '';
    }
    case 'question': {
      const number = questionNumber(locator.question);
      return number ? `题号 ${number}` : '';
    }
    case 'video': {
      const start = locatorNumber(locator.startMs);
      const end = locatorNumber(locator.endMs);
      if (start === undefined) return '';
      return end === undefined ? formatTime(start) : `${formatTime(start)}–${formatTime(end)}`;
    }
    default:
      return '';
  }
}

export function materialLocator(evidence: Pick<PackEvidence, 'evType' | 'locatorJson'>) {
  const materialId = locatorNumber(parseLocator(evidence.locatorJson).materialId);
  return [materialId ? `材料 ${materialId}` : '', readableLocator(evidence)].filter(Boolean).join(' · ');
}

export function errorMessage(error: unknown) {
  return error instanceof Error ? error.message : String(error);
}

export function requestFailure(error: unknown) {
  return { message: errorMessage(error), quotaExhausted: error instanceof ApiError && error.code === 'QUOTA_EXHAUSTED' };
}

export function webSourceHref(url: string) {
  try {
    const parsed = new URL(url);
    return parsed.protocol === 'http:' || parsed.protocol === 'https:' ? parsed.href : undefined;
  } catch {
    return undefined;
  }
}

interface Option {
  label: string;
  text: string;
}

function optionLabel(label: string) {
  const normalized = label.normalize('NFKC').trim().replace(/[.、:)]$/, '').trim();
  return /^[a-z]$/i.test(normalized) ? normalized.toUpperCase() : normalized;
}

function optionText(value: unknown) {
  return typeof value === 'string' || typeof value === 'number' || typeof value === 'boolean'
    ? String(value).trim() : '';
}

function normalizeOption(value: unknown, fallbackLabel: string): Option | null {
  let label = fallbackLabel;
  let text = optionText(value);
  if (value && typeof value === 'object' && !Array.isArray(value)) {
    const option = value as Record<string, unknown>;
    label = optionLabel(optionText(option.label)) || label;
    text = optionText(option.content ?? option.text);
  } else {
    const explicit = text.match(/^([a-zＡ-Ｚａ-ｚ])(?:[ \t]*[.．、:：)）][ \t]*|[ \t]+)(?=\S)/i);
    if (explicit) {
      label = optionLabel(explicit[1]);
      text = text.slice(explicit[0].length);
    }
  }
  return text ? { label, text } : null;
}

export function formatOptions(input: string | readonly (string | null)[] | null | undefined): {
  options: Option[];
  fallback: string | null;
} {
  let values: unknown = input;
  const raw = typeof input === 'string' ? input.trim() : '';
  const options: Option[] = [];
  if (raw) {
    try {
      values = JSON.parse(raw);
    } catch {
      return { options, fallback: raw };
    }
  }
  const entries = Array.isArray(values)
    ? Array.from(values, (value, index) => [index < 26 ? String.fromCharCode(65 + index) : String(index + 1), value] as const)
    : values && typeof values === 'object' ? Object.entries(values) : [];
  for (const [label, value] of entries) {
    const option = normalizeOption(value, optionLabel(label));
    if (option) options.push(option);
  }
  const fallback = options.length || (Array.isArray(values) && values.every((value) => value == null))
    || (values && typeof values === 'object' && Object.keys(values).length === 0) ? null : raw || null;
  return { options, fallback };
}
