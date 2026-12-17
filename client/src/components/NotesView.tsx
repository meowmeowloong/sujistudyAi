import { useEffect, useId, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { ClipboardList, GitCompareArrows, Link2, ListTree, MessageCircle, NotebookPen, Search, TableProperties } from 'lucide-react';
import { ApiError, supplementPoint } from '../api';
import type { PackContrastEvidence, PackEvidence, PackPoint, PackQuickRef, PackView, SupplementMode } from '../api';
import type { PaperTarget } from '../lib/assistantLinks';
import { evTypeLabel, groupBy, materialIcon, readableLocator, requestFailure } from '../lib/formatters';
import MockPapers from './MockPapers';
import PointSupplements from './PointSupplements';
import type { SupplementActivity } from './PointSupplements';
import RichText from './RichText';
import { useToast } from './Toast';
import { Badge } from './Ui';

const tabs = [
  { id: 'notes', label: '笔记', icon: NotebookPen },
  { id: 'evidence', label: '证据', icon: Link2 },
  { id: 'quick', label: '速查表', icon: TableProperties },
  { id: 'contrast', label: '易错辨析', icon: GitCompareArrows },
  { id: 'mock', label: '模拟卷', icon: ClipboardList },
] as const;

const statusFilters = [
  { id: 'all', label: '全部' },
  { id: 'DONE', label: '确定' },
  { id: 'PENDING_CONFIRM', label: '待确认' },
] as const;

type Tab = typeof tabs[number]['id'];
type StatusFilter = typeof statusFilters[number]['id'];

interface NotesViewProps {
  pack: PackView;
  active: boolean;
  preview: PackEvidence | null;
  citation: { pointId: number } | null;
  paperTarget?: PaperTarget | null;
  onPreview: (evidence: PackEvidence, pointName?: string, title?: string | null) => void;
  onAsk: (message: string) => void;
  onOpenSettings: () => void;
  onQuotaChanged: () => void;
}

function matchesPoint(point: PackPoint, status: StatusFilter, keyword: string) {
  if (status !== 'all' && status !== point.status) return false;
  return !keyword || [point.section, point.pointName, point.conclusion]
    .some((text) => text?.toLocaleLowerCase().includes(keyword));
}

function focusReadingTarget(id: string) {
  const target = document.getElementById(id);
  const reduceMotion = window.matchMedia?.('(prefers-reduced-motion: reduce)').matches;
  target?.focus({ preventScroll: true });
  target?.scrollIntoView?.({ block: 'start', behavior: reduceMotion ? 'instant' : 'smooth' });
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

function PackNotes({ pack, active, preview, citation, paperTarget, onPreview, onAsk, onOpenSettings, onQuotaChanged }: NotesViewProps) {
  const [tab, setTab] = useState<Tab>('notes');
  const [statusFilter, setStatusFilter] = useState<StatusFilter>('all');
  const [keyword, setKeyword] = useState('');
  const [jumpPointId, setJumpPointId] = useState<number | null>(null);
  const [supplementActivity, setSupplementActivity] = useState<Record<number, SupplementActivity | undefined>>({});
  const supplementRequests = useRef(new Map<number, AbortController>());
  const handledCitation = useRef<NotesViewProps['citation']>(null);
  const handledPaper = useRef<PaperTarget | null>(null);
  const toast = useToast();
  const viewId = useId();
  const runId = pack.pack.runId;
  const normalizedKeyword = keyword.trim().toLocaleLowerCase();
  const sectionGroups = useMemo(() => groupBy(
    pack.points.filter(({ point }) => matchesPoint(point, statusFilter, normalizedKeyword)),
    ({ point }) => point.section,
  ), [pack.points, statusFilter, normalizedKeyword]);
  const savedSupplements = useMemo(
    () => new Map(groupBy(pack.supplements ?? [], ({ pointId }) => pointId)), [pack.supplements],
  );

  useEffect(() => {
    const requests = supplementRequests.current;
    return () => {
      for (const controller of requests.values()) controller.abort();
      requests.clear();
    };
  }, []);

  useLayoutEffect(() => {
    if (!citation) {
      handledCitation.current = null;
      return;
    }
    if (!active || handledCitation.current === citation) return;
    const entry = pack.points.find(({ point }) => point.id === citation.pointId);
    if (!entry) return;

    handledCitation.current = citation;
    if (!matchesPoint(entry.point, statusFilter, normalizedKeyword)) {
      setStatusFilter('all');
      setKeyword('');
    }
    setTab('notes');
    setJumpPointId(citation.pointId);
  }, [active, citation, normalizedKeyword, pack.points, statusFilter]);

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

  function openQuickRef(ref: PackQuickRef) {
    onPreview({
      id: ref.id, evType: ref.evType, locatorJson: ref.locatorJson, snippet: ref.content, status: 'DONE', reason: null,
    });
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
      {tab === 'notes' && <div className="notes-layout">
        {sectionGroups.length > 0 && <nav className="notes-toc" aria-label="章节目录">
          <h3><ListTree aria-hidden="true" size={17} />章节目录</h3>
          <ol>
            {sectionGroups.map(([section, entries]) => <li key={section}>
              <button type="button" onClick={() => focusReadingTarget(`${viewId}-section-${entries[0].point.id}`)}>
                {section}
              </button>
            </li>)}
          </ol>
        </nav>}
        <div className="notes-content">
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
          </div>
          {sectionGroups.length === 0 && <p className="muted" role="status">
            {pack.points.length ? '没有符合条件的考点。' : '暂无考点。'}
          </p>}
          {sectionGroups.map(([section, entries]) => {
            const headingId = `${viewId}-section-${entries[0].point.id}`;
            return <section className="point-group notes-section" key={section} aria-labelledby={headingId}>
              <h3 id={headingId} tabIndex={-1}>{section}</h3>
              {entries.map(({ point, evidences }) => <article className="point-card" id={`point-card-${point.id}`}
                key={point.id} tabIndex={-1} aria-label={point.pointName}>
                <div className="note-card-header">
                  <h4>{point.pointName} <Badge status={point.status} /></h4>
                  <button type="button" className="point-ask" aria-label={`问 AI：${point.pointName}`}
                    onClick={() => onAsk(`请解释「${point.pointName}」，并说明这个考点的常见考法。`)}>
                    <MessageCircle aria-hidden="true" size={16} />问 AI
                  </button>
                </div>
                <RichText text={point.conclusion} />
                {evidences.length > 0 && <div className="evidence-chips">
                  {evidences.map((evidence) => {
                    const Icon = materialIcon(evidence.evType);
                    return <button type="button" key={evidence.id} aria-pressed={preview === evidence}
                      onClick={() => onPreview(evidence, point.pointName)}>
                      <Icon aria-hidden="true" size={15} />
                      {evTypeLabel(evidence)} <Badge status={evidence.status} />
                    </button>;
                  })}
                </div>}
                <PointSupplements point={point} saved={savedSupplements.get(point.id)}
                  activity={supplementActivity[point.id]} onOpenSettings={onOpenSettings}
                  onGenerate={(mode) => void generateSupplement(point.id, mode)} />
              </article>)}
            </section>;
          })}
        </div>
      </div>}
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
    <MockPapers key={paperTarget ? `${paperTarget.paperId}:${paperTarget.attemptId}:${paperTarget.jobId}` : 'latest'}
      id={`${viewId}-mock`} runId={runId} active={active && tab === 'mock'} target={paperTarget}
      onOpenSettings={onOpenSettings} onGenerationSettled={onQuotaChanged} />
  </section>;
}

export default function NotesView(props: NotesViewProps) {
  return <PackNotes key={props.pack.pack.runId} {...props} />;
}
