import { lazy, Suspense, useCallback, useEffect, useId, useLayoutEffect, useMemo, useRef, useState } from 'react';
import type { MouseEvent } from 'react';
import { Check, ChevronDown, ChevronRight, ClipboardList, Columns3, GitCompareArrows, GraduationCap, Layers, Link2, ListTree, Megaphone, MessageCircle, Network, NotebookPen, Play, RefreshCw, Search, TableProperties, X } from 'lucide-react';
import { ApiError, listMaterials, listQuestions, refreshPackExamFrequency, reorganizePack, setPointMastery, supplementPoint } from '../api';
import type { Material, PackContrastEvidence, PackEmphasis, PackEvidence, PackPoint, PackPointQuestion, PackQuickRef, PackView, Question, SupplementMode, VideoEmphasisCategory } from '../api';
import type { PaperTarget } from '../lib/assistantLinks';
import { errorMessage, evTypeLabel, formatTime, groupBy, materialIcon, readableLocator, requestFailure } from '../lib/formatters';
import { estimatePointWordCount, estimateReadingMinutes, formatReadingTime, summarizePointsProgress } from '../lib/readingProgress';
import MockPapers from './MockPapers';
import FlashcardsView from './FlashcardsView';
import PointSupplements from './PointSupplements';
import type { SupplementActivity } from './PointSupplements';
import RichText from './RichText';
import { useToast } from './Toast';
import { Badge, RequestNotice, Skeleton } from './Ui';

const MindmapView = lazy(() => import('./MindmapView'));

const tabs = [
  { id: 'notes', label: '笔记', icon: NotebookPen },
  { id: 'mindmap', label: '知识导图', icon: Network },
  { id: 'evidence', label: '证据', icon: Link2 },
  { id: 'quick', label: '速查表', icon: TableProperties },
  { id: 'contrast', label: '易错辨析', icon: GitCompareArrows },
  { id: 'flashcards', label: '闪卡', icon: Layers },
  { id: 'mock', label: '模拟卷', icon: ClipboardList },
] as const;

const statusFilters = [
  { id: 'all', label: '全部' },
  { id: 'DONE', label: '确定' },
  { id: 'PENDING_CONFIRM', label: '待确认' },
] as const;

type Tab = typeof tabs[number]['id'];
type StatusFilter = typeof statusFilters[number]['id'];
type SortMode = 'default' | 'heat';

const examSourceTypes = new Set(['PAST_EXAM', 'QUIZ', 'ASSIGNMENT']);

const emphasisCategoryLabels: Record<VideoEmphasisCategory, string> = {
  MUST_TEST: '必考',
  TRAP: '易错',
  SCOPE: '范围',
  HOMEWORK: '作业',
};

function emphasisCategoryLabel(category: VideoEmphasisCategory) {
  return emphasisCategoryLabels[category] ?? category;
}

function emphasisEvidence(emphasis: PackEmphasis): PackEvidence {
  return {
    id: emphasis.id,
    pointId: emphasis.pointId ?? undefined,
    evType: 'VIDEO_ASR',
    locatorJson: JSON.stringify({
      materialId: emphasis.materialId,
      startMs: emphasis.startMs,
      endMs: emphasis.endMs,
    }),
    snippet: emphasis.summary,
    status: 'DONE',
    reason: null,
  };
}

interface NotesViewProps {
  pack: PackView;
  active: boolean;
  preview: PackEvidence | null;
  citation: { pointId: number } | null;
  paperTarget?: PaperTarget | null;
  materials?: Material[];
  threePane?: boolean;
  onToggleThreePane?: () => void;
  onPreview: (evidence: PackEvidence, pointName?: string, title?: string | null) => void;
  onAsk: (message: string) => void;
  onOpenSettings: () => void;
  onQuotaChanged: () => void;
  onPackUpdated?: (pack: PackView) => void;
}

type PackNotesProps = NotesViewProps & {
  onPackRefreshed: (pack: PackView) => void;
};

function matchesPoint(point: PackPoint, status: StatusFilter, keyword: string, highFrequencyOnly = false) {
  if (status !== 'all' && status !== point.status) return false;
  if (highFrequencyOnly && (point.pastExamHits ?? 0) < 2) return false;
  return !keyword || [point.section, point.pointName, point.conclusion]
    .some((text) => text?.toLocaleLowerCase().includes(keyword));
}

function parseExamYears(value: string | null | undefined): string[] {
  if (!value) return [];
  try {
    const parsed: unknown = JSON.parse(value);
    if (!Array.isArray(parsed)) return [];
    const years = parsed
      .filter((item): item is string | number => typeof item === 'string' || typeof item === 'number')
      .map((item) => String(item).trim())
      .filter((item) => item.length > 0);
    return [...new Set(years)];
  } catch {
    return [];
  }
}

function hasExamFrequency(point: PackPoint, related: PackPointQuestion[]) {
  return (point.totalQuestionHits ?? 0) > 0 || (point.examPaperHits ?? 0) > 0 || related.length > 0;
}

function examBadgeLabel(point: PackPoint, related: PackPointQuestion[]) {
  const total = point.totalQuestionHits ?? related.length;
  const paperHits = point.examPaperHits ?? 0;
  if (paperHits > 0) return `真题 ${paperHits} 份 · 共 ${total} 题`;
  const bankCount = new Set(related.map((item) => item.materialId)).size || point.pastExamHits || 0;
  return `题库 ${bankCount} 份 · 共 ${total} 题`;
}

function focusReadingTarget(id: string) {
  const target = document.getElementById(id);
  const reduceMotion = window.matchMedia?.('(prefers-reduced-motion: reduce)').matches;
  target?.focus({ preventScroll: true });
  target?.scrollIntoView?.({ block: 'start', behavior: reduceMotion ? 'instant' : 'smooth' });
}

function isBackdropHit(event: MouseEvent<HTMLDialogElement>) {
  if (event.target !== event.currentTarget) return false;
  const { left, right, top, bottom } = event.currentTarget.getBoundingClientRect();
  const { clientX, clientY } = event;
  return clientX < left || clientX >= right || clientY < top || clientY >= bottom;
}

function ExamRefreshDialog({ runId, materials, trigger, onClose, onRefreshed, onOpenSettings }: {
  runId: string;
  materials?: Material[];
  trigger: HTMLElement | null;
  onClose: () => void;
  onRefreshed: (pack: PackView) => void;
  onOpenSettings: () => void;
}) {
  const id = useId();
  const dialogRef = useRef<HTMLDialogElement>(null);
  const closeButton = useRef<HTMLButtonElement>(null);
  const pressedBackdrop = useRef(false);
  const [fetchedMaterials, setFetchedMaterials] = useState<Material[] | null>(null);
  const [materialsLoading, setMaterialsLoading] = useState(materials === undefined);
  const [materialsError, setMaterialsError] = useState('');
  const [selectedIds, setSelectedIds] = useState<Set<number>>(() => new Set());
  const [submitting, setSubmitting] = useState(false);
  const [failure, setFailure] = useState<ReturnType<typeof requestFailure> | null>(null);

  useLayoutEffect(() => {
    const dialog = dialogRef.current;
    if (!dialog) return;
    const fallback = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    const opener = trigger ?? fallback;
    dialog.showModal();
    closeButton.current?.focus({ preventScroll: true });
    return () => {
      if (dialog.open) dialog.close();
      if (opener?.isConnected) opener.focus({ preventScroll: true });
    };
  }, [trigger]);

  useEffect(() => {
    if (materials !== undefined) return;
    const controller = new AbortController();
    setMaterialsLoading(true);
    void listMaterials(controller.signal).then((items) => {
      if (controller.signal.aborted) return;
      setFetchedMaterials(items);
      setMaterialsError('');
    }).catch((cause: unknown) => {
      if (!controller.signal.aborted) setMaterialsError(errorMessage(cause));
    }).finally(() => {
      if (!controller.signal.aborted) setMaterialsLoading(false);
    });
    return () => controller.abort();
  }, [materials]);

  const sourceMaterials = materials ?? fetchedMaterials ?? [];
  const selectable = sourceMaterials.filter((material) =>
    material.status === 'READY' && examSourceTypes.has(material.materialType));

  function toggleMaterial(materialId: number) {
    setSelectedIds((current) => {
      const next = new Set(current);
      if (next.has(materialId)) next.delete(materialId);
      else next.add(materialId);
      return next;
    });
    setFailure(null);
  }

  async function submit() {
    if (submitting) return;
    setSubmitting(true);
    setFailure(null);
    try {
      const nextPack = await refreshPackExamFrequency(runId, [...selectedIds]);
      onRefreshed(nextPack);
    } catch (cause) {
      const notice = requestFailure(cause);
      setFailure(cause instanceof ApiError && cause.status === 429 && !notice.quotaExhausted
        ? { message: notice.message || '今日免费额度已用完，请在设置中填写自己的 API Key。', quotaExhausted: true }
        : notice);
    } finally {
      setSubmitting(false);
    }
  }

  function closeFromBackdrop(event: MouseEvent<HTMLDialogElement>) {
    const wasPressedOnBackdrop = pressedBackdrop.current;
    pressedBackdrop.current = false;
    if (wasPressedOnBackdrop && isBackdropHit(event)) onClose();
  }

  return <dialog ref={dialogRef} className="exam-refresh-dialog glass" aria-labelledby={`${id}-title`}
    onMouseDown={(event) => { pressedBackdrop.current = isBackdropHit(event); }}
    onClick={closeFromBackdrop}
    onCancel={(event) => { event.preventDefault(); onClose(); }}>
    <header className="exam-refresh-header">
      <div>
        <h2 id={`${id}-title`}><RefreshCw aria-hidden="true" size={17} />补充试卷重算考频</h2>
        <p className="muted">勾选需要纳入考频统计的已就绪题库材料，重新计算这份复习笔记的考点考频。</p>
      </div>
      <button ref={closeButton} type="button" className="icon-button quiet" aria-label="关闭重算考频弹窗"
        onClick={onClose}><X aria-hidden="true" /></button>
    </header>
    {materialsLoading && <p className="muted" role="status">正在加载题库材料…</p>}
    {materialsError && <p className="error" role="alert">{materialsError}</p>}
    {!materialsLoading && !materialsError && selectable.length === 0 &&
      <p className="muted" role="status">暂无可纳入统计的已就绪真题、习题或作业材料。</p>}
    {!materialsLoading && selectable.length > 0 && <ul className="exam-refresh-materials" role="list"
      aria-label="可纳入考频统计的题库材料">
      {selectable.map((material) => {
        const selected = selectedIds.has(material.id);
        return <li key={material.id}>
          <button type="button" className="exam-refresh-material" aria-pressed={selected}
            onClick={() => toggleMaterial(material.id)}>
            {selected && <Check aria-hidden="true" size={15} />}
            <span>{evTypeLabel({ evType: material.materialType })}</span>
            <span>{material.title}</span>
          </button>
        </li>;
      })}
    </ul>}
    {failure && <RequestNotice failure={failure} onOpenSettings={onOpenSettings} />}
    <footer className="exam-refresh-footer">
      <span className="muted" role="status">{submitting ? '正在重算考频…' : `已选 ${selectedIds.size} 份材料`}</span>
      <button type="button" className="quiet" onClick={onClose}>取消</button>
      <button type="button" className="primary" disabled={submitting} onClick={() => void submit()}>
        <RefreshCw aria-hidden="true" size={15} />开始重算考频
      </button>
    </footer>
  </dialog>;
}

function ContrastSide({ name, description, evidences, preview, onPreview }: {
  name: string;
  description: string | null;
  evidences: PackContrastEvidence[];
  preview: PackEvidence | null;
  onPreview: (evidence: PackContrastEvidence) => void;
}) {
  return <article className="point-card">
    <h4>{name}</h4>
    {description && <RichText text={description} />}
    {evidences.length > 0 && <div className="evidence-chips">
      {evidences.map((evidence, index) => {
        const Icon = materialIcon(evidence.evType);
        return <button type="button" key={evidence.id}
          aria-label={`查看 ${name} 的出处 ${index + 1}`} aria-pressed={preview === evidence}
          onClick={() => onPreview(evidence)}>
          <Icon aria-hidden="true" size={15} />
          查看出处{evidences.length > 1 ? ` ${index + 1}` : ''}
        </button>;
      })}
    </div>}
  </article>;
}

function EvidenceTab({ points, preview, onPreview }: Pick<NotesViewProps, 'preview' | 'onPreview'> & {
  points: PackView['points'];
}) {
  const groups = groupBy(points.flatMap(({ point, evidences }) => evidences.map((evidence) => ({ point, evidence }))),
    ({ point }) => point.pointName);

  if (!groups.length) return <p className="muted">暂无证据。</p>;

  return groups.map(([name, entries]) => <section className="point-group" key={name}>
    <h3>{name}</h3>
    {entries.map(({ point, evidence }) => {
      const Icon = materialIcon(evidence.evType);
      return <button type="button" className="evidence-row" key={evidence.id}
        aria-pressed={preview === evidence} onClick={() => onPreview(evidence, point.pointName)}>
        <span className="evidence-heading">
          <Icon aria-hidden="true" size={16} />
          <strong>{evTypeLabel(evidence)}</strong>
          <span className="muted">{readableLocator(evidence)}</span>
          <Badge status={evidence.status} />
        </span>
        {evidence.snippet && <span className="preserve">{evidence.snippet}</span>}
        {evidence.reason && <span className="muted">{evidence.reason}</span>}
      </button>;
    })}
  </section>);
}

function PackNotes({ pack, active, preview, citation, paperTarget, materials, threePane, onToggleThreePane, onPackRefreshed, onPreview, onAsk, onOpenSettings, onQuotaChanged }: PackNotesProps) {
  const [tab, setTab] = useState<Tab>('notes');
  const [statusFilter, setStatusFilter] = useState<StatusFilter>('all');
  const [keyword, setKeyword] = useState('');
  const [jumpPointId, setJumpPointId] = useState<number | null>(null);
  const [supplementActivity, setSupplementActivity] = useState<Record<number, SupplementActivity | undefined>>({});
  const [emphasisOpen, setEmphasisOpen] = useState(true);
  const [reorganizing, setReorganizing] = useState(false);
  const [sortMode, setSortMode] = useState<SortMode>('default');
  const [highFrequencyOnly, setHighFrequencyOnly] = useState(false);
  const [expandedPoints, setExpandedPoints] = useState<Set<number>>(() => new Set());
  const [questionsByMaterial, setQuestionsByMaterial] = useState<Record<number, Question[]>>({});
  const [questionLoads, setQuestionLoads] = useState<Record<number, boolean>>({});
  const [questionFailures, setQuestionFailures] = useState<Record<number, string>>({});
  const [refreshOpen, setRefreshOpen] = useState(false);
  const [masteredIds, setMasteredIds] = useState<Set<number>>(() => new Set(pack.masteredPointIds ?? []));
  const supplementRequests = useRef(new Map<number, AbortController>());
  const questionRequests = useRef(new Map<number, AbortController>());
  const masteryRequests = useRef(new Map<number, number>());
  const refreshTrigger = useRef<HTMLButtonElement | null>(null);
  const handledCitation = useRef<NotesViewProps['citation']>(null);
  const handledPaper = useRef<PaperTarget | null>(null);
  const toast = useToast();
  const viewId = useId();
  const runId = pack.pack.runId;
  const normalizedKeyword = keyword.trim().toLocaleLowerCase();
  const allPoints = useMemo(() => pack.points.map(({ point }) => point), [pack.points]);
  const overallProgress = useMemo(
    () => summarizePointsProgress(allPoints, masteredIds),
    [allPoints, masteredIds],
  );
  const pointQuestionsByPoint = useMemo(() => {
    const map = new Map<number, PackPointQuestion[]>();
    for (const item of pack.pointQuestions ?? []) {
      const entries = map.get(item.pointId);
      if (entries) entries.push(item);
      else map.set(item.pointId, [item]);
    }
    return map;
  }, [pack.pointQuestions]);
  const sectionGroups = useMemo(() => {
    const filtered = pack.points.filter(({ point }) =>
      matchesPoint(point, statusFilter, normalizedKeyword, highFrequencyOnly));
    const ordered = sortMode === 'heat'
      ? [...filtered].sort((a, b) =>
        (b.point.examHeatScore ?? 0) - (a.point.examHeatScore ?? 0)
        || a.point.orderIndex - b.point.orderIndex)
      : filtered;
    return groupBy(ordered, ({ point }) => point.section);
  }, [highFrequencyOnly, normalizedKeyword, pack.points, sortMode, statusFilter]);
  const savedSupplements = useMemo(
    () => new Map(groupBy(pack.supplements ?? [], ({ pointId }) => pointId)), [pack.supplements],
  );
  const emphasesByPoint = useMemo(() => {
    const map = new Map<number, PackEmphasis[]>();
    for (const emphasis of pack.emphases ?? []) {
      if (emphasis.pointId === null || emphasis.pointId === undefined) continue;
      const entries = map.get(emphasis.pointId);
      if (entries) entries.push(emphasis);
      else map.set(emphasis.pointId, [emphasis]);
    }
    return map;
  }, [pack.emphases]);

  function loadQuestions(materialIds: number[]) {
    const requests = questionRequests.current;
    for (const materialId of materialIds) {
      if (questionsByMaterial[materialId] || requests.has(materialId)) continue;
      const controller = new AbortController();
      requests.set(materialId, controller);
      setQuestionLoads((current) => ({ ...current, [materialId]: true }));
      setQuestionFailures((current) => {
        if (!(materialId in current)) return current;
        const next = { ...current };
        delete next[materialId];
        return next;
      });
      void listQuestions(materialId, controller.signal).then((questions) => {
        if (controller.signal.aborted) return;
        setQuestionsByMaterial((current) => ({ ...current, [materialId]: questions }));
      }).catch((cause: unknown) => {
        if (controller.signal.aborted) return;
        setQuestionFailures((current) => ({ ...current, [materialId]: errorMessage(cause) }));
      }).finally(() => {
        if (requests.get(materialId) === controller) requests.delete(materialId);
        if (!controller.signal.aborted) {
          setQuestionLoads((current) => ({ ...current, [materialId]: false }));
        }
      });
    }
  }

  useEffect(() => {
    const requests = supplementRequests.current;
    return () => {
      for (const controller of requests.values()) controller.abort();
      requests.clear();
    };
  }, []);

  useEffect(() => {
    setMasteredIds(new Set(pack.masteredPointIds ?? []));
  }, [pack.masteredPointIds]);

  useEffect(() => {
    const requests = questionRequests.current;
    return () => {
      for (const controller of requests.values()) controller.abort();
      requests.clear();
    };
  }, []);

  useEffect(() => {
    if (!expandedPoints.size) return;
    const materialIds = new Set<number>();
    for (const pointId of expandedPoints) {
      for (const item of pointQuestionsByPoint.get(pointId) ?? []) materialIds.add(item.materialId);
    }
    if (materialIds.size) loadQuestions([...materialIds]);
    // loadQuestions 读取最新渲染的题目缓存，这里只随展开项与关联原题变化触发。
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [expandedPoints, pointQuestionsByPoint]);

  useLayoutEffect(() => {
    if (!citation) {
      handledCitation.current = null;
      return;
    }
    if (!active || handledCitation.current === citation) return;
    const entry = pack.points.find(({ point }) => point.id === citation.pointId);
    if (!entry) return;

    handledCitation.current = citation;
    if (!matchesPoint(entry.point, statusFilter, normalizedKeyword, highFrequencyOnly)) {
      setStatusFilter('all');
      setKeyword('');
      setHighFrequencyOnly(false);
    }
    setTab('notes');
    setJumpPointId(citation.pointId);
  }, [active, citation, highFrequencyOnly, normalizedKeyword, pack.points, statusFilter]);

  useLayoutEffect(() => {
    if (!active || tab !== 'notes' || jumpPointId === null) return;
    focusReadingTarget(`point-card-${jumpPointId}`);
    setJumpPointId(null);
  }, [active, jumpPointId, tab]);

  useLayoutEffect(() => {
    if (!active || handledPaper.current === (paperTarget ?? null)) return;
    if (paperTarget) setTab('mock');
    else if (!citation) setTab('notes');
    handledPaper.current = paperTarget ?? null;
  }, [active, citation, paperTarget]);

  useLayoutEffect(() => {
    if (active && tab === 'mock' && paperTarget) focusReadingTarget(`${viewId}-mock`);
  }, [active, paperTarget, tab, viewId]);

  async function generateSupplement(pointId: number, mode: SupplementMode) {
    const requests = supplementRequests.current;
    if (requests.has(pointId)) return;
    const controller = new AbortController();
    requests.set(pointId, controller);
    setSupplementActivity((current) => ({
      ...current, [pointId]: { pendingMode: mode, failure: null, added: current[pointId]?.added ?? [] },
    }));

    let record: Awaited<ReturnType<typeof supplementPoint>> | undefined;
    let failure: SupplementActivity['failure'] = null;
    try {
      record = await supplementPoint(runId, pointId, mode, controller.signal);
    } catch (cause) {
      const notice = requestFailure(cause);
      failure = cause instanceof ApiError && cause.status === 429 && !notice.quotaExhausted
        ? { message: '今日免费额度已用完，请在设置中填写自己的 API Key。', quotaExhausted: true }
        : notice;
    } finally {
      if (requests.get(pointId) === controller) requests.delete(pointId);
      if (!controller.signal.aborted) {
        const result = record;
        setSupplementActivity((current) => {
          const added = current[pointId]?.added ?? [];
          return { ...current, [pointId]: { pendingMode: null, failure, added: result ? [...added, result] : added } };
        });
        if (result) toast('已补充考点。', 'success');
        onQuotaChanged();
      }
    }
  }

  function toggleExamDetails(pointId: number) {
    setExpandedPoints((current) => {
      const next = new Set(current);
      if (next.has(pointId)) next.delete(pointId);
      else next.add(pointId);
      return next;
    });
  }

  function toggleMastered(pointId: number) {
    const nextMastered = !masteredIds.has(pointId);
    const seq = (masteryRequests.current.get(pointId) ?? 0) + 1;
    masteryRequests.current.set(pointId, seq);
    setMasteredIds((current) => {
      const next = new Set(current);
      if (nextMastered) next.add(pointId);
      else next.delete(pointId);
      return next;
    });
    void setPointMastery(runId, pointId, nextMastered).then((result) => {
      if (masteryRequests.current.get(pointId) !== seq) return;
      if (result?.masteredPointIds) setMasteredIds(new Set(result.masteredPointIds));
    }).catch((cause: unknown) => {
      if (masteryRequests.current.get(pointId) !== seq) return;
      setMasteredIds((current) => {
        const next = new Set(current);
        if (nextMastered) next.delete(pointId);
        else next.add(pointId);
        return next;
      });
      toast(errorMessage(cause) || '更新考点掌握状态失败，请重试。', 'error');
    });
  }

  async function handleReorganize() {
    if (reorganizing) return;
    setReorganizing(true);
    try {
      const updated = await reorganizePack(runId);
      onPackRefreshed(updated);
      toast('已完成目录归并与标题整理。', 'success');
    } catch (cause) {
      toast(errorMessage(cause) || '整理目录失败，请重试。', 'error');
    } finally {
      setReorganizing(false);
    }
  }

  function openQuickRef(ref: PackQuickRef) {
    onPreview({
      id: ref.id, evType: ref.evType, locatorJson: ref.locatorJson, snippet: ref.content, status: 'DONE', reason: null,
    });
  }

  function jumpFromMindmap(pointId: number) {
    setStatusFilter('all');
    setKeyword('');
    setHighFrequencyOnly(false);
    setTab('notes');
    setJumpPointId(pointId);
  }

  return <section className="notes-view" hidden={!active}>
    <nav className="tabs" aria-label="复习笔记视图">
      {tabs.map(({ id, label, icon: Icon }) => <button key={id} type="button" aria-pressed={tab === id}
        aria-controls={`${viewId}-${id}`} onClick={() => setTab(id)}>
        <Icon aria-hidden="true" size={17} />
        {label}
      </button>)}
    </nav>
    <div id={`${viewId}-notes`} hidden={tab !== 'notes'}>
      {tab === 'notes' && <>
        <section className="notes-progress-banner glass" aria-label="掌握进度与预计阅读时间">
          <div className="notes-progress-summary">
            <span className="notes-progress-mastered">
              已掌握 {overallProgress.mastered} / {overallProgress.total} 个考点 · {overallProgress.percent}%
            </span>
            <span className="notes-progress-time">全篇预计 {formatReadingTime(overallProgress.totalMinutes)}</span>
            <span className="notes-progress-remaining">剩余未掌握 {formatReadingTime(overallProgress.remainingMinutes)}</span>
          </div>
          <progress className="notes-progress-bar" value={overallProgress.percent} max={100}
            aria-label="考点掌握进度" />
        </section>
        <div className="notes-layout">
        {sectionGroups.length > 0 && <nav className="notes-toc" aria-label="章节目录">
          <h3><ListTree aria-hidden="true" size={17} />章节目录</h3>
          <ol>
            {sectionGroups.map(([section, entries]) => {
              const chapterProgress = summarizePointsProgress(entries.map(({ point }) => point), masteredIds);
              const chapterDone = chapterProgress.total > 0 && chapterProgress.percent === 100;
              return <li key={section}>
                <div className="notes-toc-item">
                  <button type="button" onClick={() => focusReadingTarget(`${viewId}-section-${entries[0].point.id}`)}>
                    {section}
                  </button>
                  <span className="notes-toc-meta">
                    {chapterDone
                      ? <span className="notes-toc-badge notes-toc-badge--done"><Check aria-hidden="true" size={12} />已完成</span>
                      : <span className="notes-toc-badge">{chapterProgress.mastered}/{chapterProgress.total} · {chapterProgress.percent}%</span>}
                    <span className="notes-toc-time">{formatReadingTime(chapterProgress.totalMinutes)}</span>
                  </span>
                </div>
              </li>;
            })}
          </ol>
        </nav>}
        <div className="notes-content">
          {(pack.emphases?.length ?? 0) > 0 && <section className="classroom-emphasis glass"
            aria-label="老师课堂叮嘱与考试范围">
            <button type="button" className="classroom-emphasis-toggle" aria-expanded={emphasisOpen}
              onClick={() => setEmphasisOpen((open) => !open)}>
              <span className="classroom-emphasis-title">
                <Megaphone aria-hidden="true" size={17} />
                老师课堂叮嘱与考试范围
              </span>
              <span className="classroom-emphasis-count">{pack.emphases?.length} 条</span>
              {emphasisOpen
                ? <ChevronDown aria-hidden="true" size={16} />
                : <ChevronRight aria-hidden="true" size={16} />}
            </button>
            {emphasisOpen && <ul className="emphasis-list" role="list" aria-label="课堂叮嘱条目">
              {(pack.emphases ?? []).map((emphasis, index) => <li key={emphasis.id ?? index}>
                <button type="button" className="emphasis-row"
                  onClick={() => onPreview(emphasisEvidence(emphasis), emphasis.summary)}>
                  <span className="emphasis-row-body">
                    <span className="emphasis-meta">
                      <span className={`emphasis-tag emphasis-tag--${emphasis.category.toLocaleLowerCase()}`}>
                        {emphasisCategoryLabel(emphasis.category)}
                      </span>
                      <time dateTime={`PT${emphasis.startMs / 1000}S`}>
                        {formatTime(emphasis.startMs)}–{formatTime(emphasis.endMs)}
                      </time>
                    </span>
                    <span>{emphasis.summary}</span>
                  </span>
                  <Play aria-hidden="true" />
                </button>
              </li>)}
            </ul>}
          </section>}
          <div className="notes-toolbar">
            <label className="notes-search">
              <Search aria-hidden="true" size={17} />
              <input type="search" aria-label="搜索考点" placeholder="搜索考点或章节"
                value={keyword} onChange={(event) => setKeyword(event.target.value)} />
            </label>
            <div className="notes-filters" role="group" aria-label="考点状态">
              {statusFilters.map(({ id, label }) => <button key={id} type="button" aria-pressed={statusFilter === id}
                onClick={() => setStatusFilter(id)}>{label}</button>)}
            </div>
            <div className="notes-pill-group" role="group" aria-label="考点排序">
              <button type="button" aria-pressed={sortMode === 'default'}
                onClick={() => setSortMode('default')}>默认章节序</button>
              <button type="button" aria-pressed={sortMode === 'heat'}
                onClick={() => setSortMode('heat')}>考频高优先</button>
            </div>
            <button type="button" className="notes-freq-toggle" aria-pressed={highFrequencyOnly}
              onClick={() => setHighFrequencyOnly((value) => !value)}>
              <GraduationCap aria-hidden="true" size={15} />真题高频
            </button>
            {onToggleThreePane && <button type="button" className="notes-three-pane-toggle"
              aria-pressed={Boolean(threePane)} onClick={onToggleThreePane}>
              <Columns3 aria-hidden="true" size={15} />三栏对照
            </button>}
            <button type="button" className="notes-refresh-trigger" disabled={reorganizing}
              onClick={() => void handleReorganize()}>
              <ListTree aria-hidden="true" size={15} />{reorganizing ? '正在整理…' : '重新整理目录'}
            </button>
            <button type="button" className="notes-refresh-trigger"
              onClick={(event) => {
                refreshTrigger.current = event.currentTarget;
                setRefreshOpen(true);
              }}>
              <RefreshCw aria-hidden="true" size={15} />补充试卷重算考频
            </button>
          </div>
          {sectionGroups.length === 0 && <p className="muted" role="status">
            {pack.points.length ? '没有符合条件的考点。' : '暂无考点。'}
          </p>}
          {sectionGroups.map(([section, entries]) => {
            const headingId = `${viewId}-section-${entries[0].point.id}`;
            return <section className="point-group notes-section" key={section} aria-labelledby={headingId}>
              <h3 id={headingId} tabIndex={-1}>{section}</h3>
              {entries.map(({ point, evidences }) => {
                const relatedQuestions = pointQuestionsByPoint.get(point.id) ?? [];
                const showExamFrequency = hasExamFrequency(point, relatedQuestions);
                const examYears = parseExamYears(point.examYearsJson);
                const detailsOpen = expandedPoints.has(point.id);
                const isMastered = masteredIds.has(point.id);
                return <article className="point-card" id={`point-card-${point.id}`}
                  key={point.id} tabIndex={-1} aria-label={point.pointName}>
                  <div className="note-card-header">
                    <h4>{point.pointName} <Badge status={point.status} /></h4>
                    <div className="note-card-actions">
                      <span className="point-reading-time">
                        {formatReadingTime(estimateReadingMinutes(estimatePointWordCount(point)))}
                      </span>
                      <button type="button" className="point-mastery-toggle" aria-pressed={isMastered}
                        aria-label={isMastered ? `取消已掌握：${point.pointName}` : `标记已掌握：${point.pointName}`}
                        onClick={() => toggleMastered(point.id)}>
                        <Check aria-hidden="true" size={15} />已掌握
                      </button>
                      <button type="button" className="point-ask" aria-label={`问 AI：${point.pointName}`}
                        onClick={() => onAsk(`请解释「${point.pointName}」，并说明这个考点的常见考法。`)}>
                        <MessageCircle aria-hidden="true" size={16} />问 AI
                      </button>
                    </div>
                  </div>
                  <RichText text={point.conclusion} />
                  {showExamFrequency && <div className="exam-frequency">
                    <button type="button" className="exam-frequency-badge" aria-expanded={detailsOpen}
                      onClick={() => toggleExamDetails(point.id)}>
                      <GraduationCap aria-hidden="true" size={15} />
                      {examBadgeLabel(point, relatedQuestions)}
                    </button>
                    {examYears.length > 0 && <ul className="exam-year-pills" role="list"
                      aria-label={`${point.pointName}的命中考试年份`}>
                      {examYears.map((year) => <li className="exam-year-pill" key={year}>{year}</li>)}
                    </ul>}
                  </div>}
                  {showExamFrequency && detailsOpen && <section className="exam-related-questions"
                    aria-label="关联历年原题">
                    <h5><GraduationCap aria-hidden="true" size={14} />关联历年原题</h5>
                    {relatedQuestions.length === 0
                      ? <p className="muted" role="status">暂无关联原题。</p>
                      : <ul className="exam-related-list" role="list" aria-label={`${point.pointName}的关联历年原题`}>
                        {relatedQuestions.map((item) => {
                          const materialQuestions = questionsByMaterial[item.materialId];
                          const failure = questionFailures[item.materialId];
                          const loading = questionLoads[item.materialId]
                            || (!materialQuestions && !failure);
                          const question = materialQuestions?.find(({ id }) => id === item.questionId);
                          const questionNo = question?.questionNo?.trim() ?? '';
                          function previewQuestion() {
                            if (!question || !questionNo) return;
                            onPreview({
                              id: item.id,
                              pointId: item.pointId,
                              evType: item.sourceType,
                              locatorJson: JSON.stringify({ materialId: item.materialId, question: question.questionNo }),
                              snippet: question.stem,
                              status: 'DONE',
                              reason: item.matchReason,
                            }, point.pointName);
                          }
                          return <li key={item.id}>
                            <button type="button" className="exam-question-row"
                              disabled={!question || !questionNo} onClick={previewQuestion}>
                              <span className="exam-question-meta">
                                {item.yearTag && <span className="exam-year-pill">{item.yearTag}</span>}
                                <span className="exam-source-pill">{evTypeLabel({ evType: item.sourceType })}</span>
                                {item.isRepeatStem && <span className="exam-repeat-pill">往年原题重现</span>}
                                <span className="exam-question-number">
                                  {loading
                                    ? '正在加载原题…'
                                    : failure
                                      ? '原题加载失败'
                                      : questionNo
                                        ? `第 ${questionNo} 题`
                                        : '未匹配到原题'}
                                </span>
                              </span>
                              {loading
                                ? <span className="muted">正在读取题目内容…</span>
                                : failure
                                  ? <span className="error">{failure}</span>
                                  : question?.stem
                                    ? <span className="exam-question-stem">{question.stem}</span>
                                    : null}
                              {item.matchReason && <span className="exam-question-reason">{item.matchReason}</span>}
                            </button>
                          </li>;
                        })}
                      </ul>}
                  </section>}
                  {(evidences.length > 0 || (emphasesByPoint.get(point.id)?.length ?? 0) > 0) &&
                    <div className="evidence-chips">
                      {evidences.map((evidence) => {
                        const Icon = materialIcon(evidence.evType);
                        return <button type="button" key={evidence.id} aria-pressed={preview === evidence}
                          onClick={() => onPreview(evidence, point.pointName)}>
                          <Icon aria-hidden="true" size={15} />
                          {evTypeLabel(evidence)} <Badge status={evidence.status} />
                        </button>;
                      })}
                      {(emphasesByPoint.get(point.id) ?? []).map((emphasis, index) => <button type="button"
                        key={`emphasis-${emphasis.id ?? index}`} className="emphasis-badge"
                        onClick={() => onPreview(emphasisEvidence(emphasis), point.pointName)}>
                        <Megaphone aria-hidden="true" size={14} />
                        老师强调 · {emphasisCategoryLabel(emphasis.category)} {formatTime(emphasis.startMs)}
                      </button>)}
                    </div>}
                  <PointSupplements point={point} saved={savedSupplements.get(point.id)}
                    activity={supplementActivity[point.id]} onOpenSettings={onOpenSettings}
                    onGenerate={(mode) => void generateSupplement(point.id, mode)} />
                </article>;
              })}
            </section>;
          })}
        </div>
        </div>
      </>}
    </div>
    <div id={`${viewId}-mindmap`} hidden={tab !== 'mindmap'}>
      {tab === 'mindmap' && <Suspense fallback={<Skeleton label="正在加载知识导图…" />}>
        <MindmapView pack={pack} masteredIds={masteredIds} onSelectPoint={jumpFromMindmap} />
      </Suspense>}
    </div>
    <div id={`${viewId}-evidence`} hidden={tab !== 'evidence'}>
      {tab === 'evidence' && <EvidenceTab points={pack.points} preview={preview} onPreview={onPreview} />}
    </div>
    <div id={`${viewId}-quick`} hidden={tab !== 'quick'}>
      {tab === 'quick' && ((pack.quickRefs?.length ?? 0) ? <div className="point-group">
        {pack.quickRefs.map((ref) => <button type="button" className="evidence-row notes-quick-row" key={ref.id}
          onClick={() => openQuickRef(ref)}>
          <span className="preserve">{ref.content}</span>
          <small className="muted">{readableLocator(ref)}</small>
        </button>)}
      </div> : <p className="muted">暂无速查条目。</p>)}
    </div>
    <div id={`${viewId}-contrast`} hidden={tab !== 'contrast'}>
      {tab === 'contrast' && ((pack.contrasts?.length ?? 0) ? pack.contrasts.map((contrast) => {
        const title = contrast.title || `${contrast.leftName} 与 ${contrast.rightName}`;
        return <section className="point-group" key={contrast.id}>
          <h3>{title}</h3>
          <div className="notes-contrast-grid">
            <ContrastSide name={contrast.leftName} description={contrast.leftDesc}
              evidences={contrast.leftEvidence} preview={preview}
              onPreview={(evidence) => onPreview(evidence, undefined, title)} />
            <ContrastSide name={contrast.rightName} description={contrast.rightDesc}
              evidences={contrast.rightEvidence} preview={preview}
              onPreview={(evidence) => onPreview(evidence, undefined, title)} />
          </div>
        </section>;
      }) : <p className="muted">暂无易错辨析。</p>)}
    </div>
    <div id={`${viewId}-flashcards`} hidden={tab !== 'flashcards'}>
      {tab === 'flashcards' && <FlashcardsView pack={pack} active={tab === 'flashcards'} />}
    </div>
    <MockPapers key={paperTarget ? `${paperTarget.paperId}:${paperTarget.attemptId}:${paperTarget.jobId}` : 'latest'}
      id={`${viewId}-mock`} runId={runId} active={active && tab === 'mock'} target={paperTarget}
      onOpenSettings={onOpenSettings} onGenerationSettled={onQuotaChanged} />
    {refreshOpen && <ExamRefreshDialog runId={runId} materials={materials} trigger={refreshTrigger.current}
      onClose={() => setRefreshOpen(false)}
      onRefreshed={(nextPack) => {
        setRefreshOpen(false);
        toast('考频已重算。', 'success');
        onPackRefreshed(nextPack);
      }}
      onOpenSettings={onOpenSettings} />}
  </section>;
}

export default function NotesView(props: NotesViewProps) {
  const [activePack, setActivePack] = useState(props.pack);
  useEffect(() => {
    setActivePack(props.pack);
  }, [props.pack]);
  const { onPackUpdated, onQuotaChanged } = props;
  const handlePackRefreshed = useCallback((nextPack: PackView) => {
    setActivePack(nextPack);
    onPackUpdated?.(nextPack);
    onQuotaChanged();
  }, [onPackUpdated, onQuotaChanged]);
  return <PackNotes key={activePack.pack.runId} {...props} pack={activePack}
    onPackRefreshed={handlePackRefreshed} />;
}
