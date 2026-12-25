import type { MouseEvent } from 'react';
import type { AssistantToolEvent } from '../api';

export type PaperTarget = { paperId: number | null; attemptId: number | null; jobId: string | null };

export function assistantPath(sessionId: string | null) {
  return sessionId ? `/assistant/${encodeURIComponent(sessionId)}` : '/assistant';
}

export function readAssistantPath(pathname = window.location.pathname) {
  const match = /^\/assistant(?:\/([^/]+))?\/?$/.exec(pathname);
  if (!match) return undefined;
  try {
    return match[1] ? decodeURIComponent(match[1]) : null;
  } catch {
    return null;
  }
}

function numericId(params: URLSearchParams, name: string) {
  const value = params.get(name);
  const number = Number(value);
  return /^\d+$/.test(value ?? '') && Number.isSafeInteger(number) && number > 0 ? number : null;
}

export function readStudyTarget(search: string) {
  const params = new URLSearchParams(search);
  const paperId = numericId(params, 'paperId');
  const attemptId = numericId(params, 'attemptId');
  const jobId = params.get('jobId')?.trim() || null;
  return {
    pointId: numericId(params, 'pointId'),
    paper: paperId || attemptId || jobId ? { paperId, attemptId, jobId } : null,
  };
}

export function studyPath(runId: string | null, target?: Partial<PaperTarget> & { pointId?: number }) {
  if (!runId) return '/';
  const query = new URLSearchParams({ runId });
  if (target?.paperId) query.set('paperId', String(target.paperId));
  if (target?.attemptId) query.set('attemptId', String(target.attemptId));
  if (target?.jobId) query.set('jobId', target.jobId);
  if (target?.pointId) query.set('pointId', String(target.pointId));
  return `/?${query}`;
}

export function toolResultLink(tool: AssistantToolEvent) {
  if (tool.status !== 'completed' || !tool.runId) return null;
  if (tool.attemptId) return { href: studyPath(tool.runId, tool), label: '查看批改结果' };
  if (tool.paperId) return { href: studyPath(tool.runId, tool), label: '查看模拟卷' };
  if (tool.jobId) return { href: studyPath(tool.runId, tool), label: '查看出题进度' };
  if (tool.name === 'reorganize_note_outline' || tool.name === 'supplement_uncertain_points') {
    return { href: studyPath(tool.runId), label: '查看复习笔记' };
  }
  return null;
}

export function followLink(event: MouseEvent<HTMLAnchorElement>, navigate: (href: string) => void) {
  if (event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
  event.preventDefault();
  navigate(event.currentTarget.getAttribute('href')!);
}
