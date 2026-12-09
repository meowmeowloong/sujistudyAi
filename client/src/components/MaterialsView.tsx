import { useCallback, useEffect, useId, useLayoutEffect, useMemo, useRef, useState } from 'react';
import type { ReactNode } from 'react';
import { FileQuestion, RotateCw, Search, Sparkles } from 'lucide-react';
import { deleteMaterial, getMaterial, listQuestions, prepareMaterial } from '../api';
import type { Material, MaterialType, Question } from '../api';
import { errorMessage, formatTime, groupBy, materialIcon } from '../lib/formatters';
import { isMarkdownTitle, materialTypes, stageLabels } from '../lib/materials';
import MaterialUpload from '../MaterialUpload';
import RichText from './RichText';
import { useToast } from './Toast';
import { GlassSelect } from './GlassSelect';
import { Skeleton } from './Ui';

type Props = {
  userId?: number;
  materials: Material[];
  loading: boolean;
  loadError: string;
  onRefresh: () => void;
  onCountChange?: (count: number) => void;
  onGenerate: (ids: number[]) => void;
  busy: boolean;
  active: boolean;
  onPreviewMaterial: (material: Material, trigger: HTMLButtonElement) => void;
  onFilterChange: () => void;
  onOpenSummary: (material: Material, trigger: HTMLButtonElement) => void;
  onMaterialDeleted: (materialId: number) => void;
  isMaterialDeleted: (materialId: number) => boolean;
  history: ReactNode;
  generation: ReactNode;
};

type MaterialReceipt = { material: Material; snapshot: Material[] };
type RetryState = { pending: boolean; error?: string };
type StatusFilter = 'ALL' | 'READY' | 'FAILED';
type DeleteIntent = { kind: 'single'; material: Material } | { kind: 'failed' };

const groupLabels = ['视频', '讲义', '真题与练习'] as const;
const groupByType: Record<MaterialType, (typeof groupLabels)[number]> = {
  VIDEO: '视频',
  LECTURE_PDF: '讲义',
  SLIDE: '讲义',
  QUIZ: '真题与练习',
  ASSIGNMENT: '真题与练习',
  PAST_EXAM: '真题与练习',
};
const dateFormat = new Intl.DateTimeFormat('zh-CN', {
  year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hour12: false,
});

function typeLabel(type: string) {
  return Object.hasOwn(materialTypes, type) ? materialTypes[type as MaterialType].label : type;
}

function groupLabel(type: string) {
  return Object.hasOwn(groupByType, type) ? groupByType[type as MaterialType] : '讲义';
}

function MaterialMetadata({ material }: { material: Material }) {
  const { materialType, durationSec, pageCount, createdAt } = material;
  const date = createdAt ? new Date(createdAt) : null;
  const size = materialType === 'VIDEO'
    ? (durationSec && durationSec > 0 ? formatTime(durationSec * 1000) : null)
    : (pageCount && pageCount > 0 ? `${pageCount} 页` : null);
  return <p className="material-metadata muted">
    {typeLabel(materialType)}{size && ` · ${size}`}
    {date && !Number.isNaN(date.getTime()) && <> · <time dateTime={createdAt ?? undefined}>{dateFormat.format(date)}</time></>}
  </p>;
}

function MaterialStatus({ material }: { material: Material }) {
  switch (material.status) {
    case 'READY':
      return <span className="material-status" data-status="ready">已就绪</span>;
    case 'FAILED':
      return <span className="material-status" data-status="failed">预处理失败</span>;
    case 'PROCESSING':
      return <span className="material-status" data-status="processing" role="status">
        {material.preprocessStage === 'FRAMES' ? '关键帧识别'
          : material.preprocessStage ? stageLabels[material.preprocessStage] ?? '正在预处理' : '排队中'}
      </span>;
    default:
      return <span className="material-status">{material.status === 'CREATED' ? '未完成上传' : '待处理'}</span>;
  }
}

function MaterialExamples({ materialId }: { materialId: number }) {
  const [questions, setQuestions] = useState<Question[] | null>(null);
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    const controller = new AbortController();
    void listQuestions(materialId, controller.signal).then((items) => {
      if (!controller.signal.aborted) setQuestions(items);
    }).catch(() => {
      if (!controller.signal.aborted) setFailed(true);
    });
    return () => controller.abort();
  }, [materialId]);

  if (failed) return <p role="alert" className="error">例题加载失败。</p>;
  if (questions === null) return <Skeleton label="正在加载例题…" />;
  if (questions.length === 0) return <p role="status" className="muted">暂未识别到例题。</p>;
  return <>
    <p role="status" className="muted">例题 {questions.length} 道</p>
    <ol>{questions.map((question) => <li key={question.id}><RichText text={question.stem} /></li>)}</ol>
  </>;
}

export default function MaterialsView({
  userId, materials, loading, loadError, onRefresh, onCountChange, onGenerate, busy, active,
  onPreviewMaterial, onFilterChange, onOpenSummary, onMaterialDeleted, isMaterialDeleted, history, generation,
}: Props) {
  const id = useId();
  const toast = useToast();
  const [search, setSearch] = useState('');
  const [statusFilter, setStatusFilter] = useState<StatusFilter>('ALL');
  const [selected, setSelected] = useState<Set<number>>(() => new Set());
  const [examplesId, setExamplesId] = useState<number | null>(null);
  const [receipts, setReceipts] = useState<Map<number, MaterialReceipt>>(() => new Map());
  const [retryStates, setRetryStates] = useState<Record<number, RetryState | undefined>>({});
  const [deleteIntent, setDeleteIntent] = useState<DeleteIntent | null>(null);
  const [deletingIds, setDeletingIds] = useState<Set<number> | null>(null);
  const deleteRequest = useRef<Set<number> | null>(null);
  const deleteDialog = useRef<HTMLDialogElement>(null);
  const deleteTrigger = useRef<HTMLButtonElement | null>(null);
  const cancelDelete = useRef<HTMLButtonElement>(null);
  const searchInput = useRef<HTMLInputElement>(null);
  const retryRequests = useRef(new Map<number, AbortController>());
  const serverSnapshot = useRef(materials);
  serverSnapshot.current = materials;

  useEffect(() => {
    const requests = retryRequests.current;
    return () => {
      deleteRequest.current = null;
      for (const controller of requests.values()) controller.abort();
      requests.clear();
    };
  }, []);

  useEffect(() => {
    setReceipts((previous) => {
      if (previous.size === 0) return previous;
      const next = new Map(previous);
      for (const material of materials) {
        if (next.get(material.id)?.snapshot !== materials) next.delete(material.id);
      }
      return next.size === previous.size ? previous : next;
    });
  }, [materials]);

  const currentMaterials = useMemo(() => {
    const byId = new Map(materials.map((material) => [material.id, material]));
    for (const [materialId, { material, snapshot }] of receipts) {
      if (snapshot === materials || !byId.has(materialId)) byId.set(materialId, material);
    }
    return [...byId.values()];
  }, [materials, receipts]);

  const materialCount = currentMaterials.length;
  useEffect(() => {
    onCountChange?.(materialCount);
  }, [materialCount, onCountChange]);

  const processingCount = currentMaterials.filter(({ status }) => status === 'PROCESSING').length;
  const processing = processingCount > 0;
  useEffect(() => {
    if (!processing || loading) return;
    const timer = window.setInterval(onRefresh, loadError ? 10_000 : 3000);
    return () => window.clearInterval(timer);
  }, [processing, loading, loadError, onRefresh]);

  const receiveMaterial = useCallback((material: Material) => {
    if (isMaterialDeleted(material.id)) return false;
    const snapshot = serverSnapshot.current;
    setReceipts((previous) => new Map(previous).set(material.id, { material, snapshot }));
    onRefresh();
    return true;
  }, [isMaterialDeleted, onRefresh]);

  const readyMaterialIds = new Set(currentMaterials.filter(({ status }) => status === 'READY').map(({ id }) => id));
  const selectedReady = [...selected].filter((materialId) => readyMaterialIds.has(materialId));
  const failedMaterials = currentMaterials.filter(({ status }) => status === 'FAILED');
  const keyword = search.trim().toLocaleLowerCase();
  const groups = useMemo(() => {
    const visible = currentMaterials.filter(({ title, materialType, status }) =>
      (statusFilter === 'ALL' || status === statusFilter) &&
      [title, typeLabel(materialType), groupLabel(materialType)].some((text) => text.toLocaleLowerCase().includes(keyword)));
    return new Map(groupBy(visible, ({ materialType }) => groupLabel(materialType)));
  }, [currentMaterials, keyword, statusFilter]);

  const confirmation = active ? deleteIntent : null;
  const deleteTargets = !confirmation ? [] : confirmation.kind === 'failed' ? failedMaterials
    : currentMaterials.filter(({ id }) => id === confirmation.material.id);
  const hasActiveRetry = (items: Material[]) => items.some(({ id }) => retryStates[id]?.pending);

  useEffect(() => {
    if (!active) setDeleteIntent(null);
  }, [active]);

  useLayoutEffect(() => {
    if (!confirmation) {
      const trigger = deleteTrigger.current;
      deleteTrigger.current = null;
      if (active && trigger) {
        (trigger.isConnected && !trigger.disabled ? trigger : searchInput.current)?.focus({ preventScroll: true });
      }
      return;
    }
    const dialog = deleteDialog.current;
    if (!dialog) return;
    dialog.showModal();
    cancelDelete.current?.focus({ preventScroll: true });
    return () => { if (dialog.open) dialog.close(); };
  }, [active, confirmation]);

  function select(ids: number[], checked: boolean) {
    setSelected((previous) => {
      const next = new Set(previous);
      for (const materialId of ids) {
        if (checked) next.add(materialId);
        else next.delete(materialId);
      }
      return next;
    });
  }

  async function retry(materialId: number) {
    if (retryRequests.current.has(materialId) || deleteRequest.current?.has(materialId)) return;
    const controller = new AbortController();
    retryRequests.current.set(materialId, controller);
    setRetryStates((previous) => ({ ...previous, [materialId]: { pending: true } }));
    let error: string | undefined;
    try {
      const current = await getMaterial(materialId, controller.signal);
      if (controller.signal.aborted) return;
      const material = current.status === 'FAILED' ? await prepareMaterial(materialId) : current;
      if (controller.signal.aborted) return;
      if (receiveMaterial(material) && current.status === 'FAILED' && material.status === 'PROCESSING') {
        toast('已提交预处理重试。', 'info');
      }
    } catch (cause) {
      error = errorMessage(cause) || '重试请求失败，请重试。';
    } finally {
      retryRequests.current.delete(materialId);
      if (!controller.signal.aborted) {
        setRetryStates((previous) => ({ ...previous, [materialId]: { pending: false, error } }));
      }
    }
  }

  function openDeletion(intent: DeleteIntent, trigger: HTMLButtonElement) {
    if (deleteRequest.current) return;
    deleteTrigger.current = trigger;
    setDeleteIntent(intent);
  }

  async function confirmDeletion() {
    if (!confirmation || deleteRequest.current || deleteTargets.length === 0 ||
        deleteTargets.some(({ id }) => retryRequests.current.has(id))) return;
    const ids = new Set(deleteTargets.map(({ id }) => id));
    deleteRequest.current = ids;
    setDeletingIds(ids);
    let failed = 0;
    let failure = '';
    for (const materialId of ids) {
      if (deleteRequest.current !== ids) return;
      try {
        await deleteMaterial(materialId);
      } catch (cause) {
        failed += 1;
        failure = errorMessage(cause);
        continue;
      }
      if (deleteRequest.current !== ids) return;
      onMaterialDeleted(materialId);
      select([materialId], false);
      setExamplesId((openId) => openId === materialId ? null : openId);
      setReceipts((previous) => {
        if (!previous.has(materialId)) return previous;
        const next = new Map(previous);
        next.delete(materialId);
        return next;
      });
    }
    if (deleteRequest.current !== ids) return;
    deleteRequest.current = null;
    setDeletingIds(null);
    setDeleteIntent(null);
    if (confirmation.kind === 'single') {
      if (failed) toast(`删除失败。${failure || '请稍后重试。'}`, 'error');
      else toast('已删除材料。', 'success');
    } else {
      const deleted = ids.size - failed;
      toast(failed ? `已删除 ${deleted} 份材料，${failed} 份删除失败。` : `已删除 ${deleted} 份失败材料。`,
        failed ? 'error' : 'success');
    }
  }

  const handleMaterialDeleted = useCallback((materialId: number) => {
    onMaterialDeleted(materialId);
    setSelected((previous) => {
      if (!previous.has(materialId)) return previous;
      const next = new Set(previous);
      next.delete(materialId);
      return next;
    });
    setExamplesId((openId) => openId === materialId ? null : openId);
    setReceipts((previous) => {
      if (!previous.has(materialId)) return previous;
      const next = new Map(previous);
      next.delete(materialId);
      return next;
    });
  }, [onMaterialDeleted]);

  return <div className="materials-view">
    <header className="materials-heading">
      <div className="materials-heading-title glass heading-pill">
        <h1 id={`${id}-heading`}>材料库</h1>
        <p className="material-metadata muted">{materialCount} 份材料 · {readyMaterialIds.size} 份已就绪 · {processingCount} 份处理中</p>
      </div>
      {failedMaterials.length > 0 && <button type="button" className="material-text-action danger-action" aria-haspopup="dialog"
        disabled={deletingIds !== null || hasActiveRetry(failedMaterials)}
        onClick={(event) => openDeletion({ kind: 'failed' }, event.currentTarget)}>一键清理失败项</button>}
    </header>
    <MaterialUpload userId={userId} onUploaded={receiveMaterial} onMaterialDeleted={handleMaterialDeleted}
      materials={currentMaterials} materialsLoaded={!loading && !loadError} isMaterialDeleted={isMaterialDeleted} />
    <section className="materials-panel" aria-labelledby={`${id}-heading`}>
      <div className="material-toolbar">
        <label className="material-search glass control-pill">
          <Search aria-hidden="true" />
          <input ref={searchInput} type="search" aria-label="搜索材料" placeholder="搜索材料标题或类型" value={search}
            onChange={(event) => { setSearch(event.target.value); onFilterChange(); }} />
        </label>
        {materialCount > 0 && (
          <GlassSelect
            className="control-pill-select"
            aria-label="材料状态"
            value={statusFilter}
            options={[
              { value: 'ALL', label: '全部' },
              { value: 'READY', label: '就绪' },
              { value: 'FAILED', label: '失败' },
            ]}
            onChange={(value) => { setStatusFilter(value as StatusFilter); onFilterChange(); }}
          />
        )}
        <button type="button" className="glass control-pill" aria-label="刷新材料" title="刷新材料" disabled={loading} onClick={onRefresh}>
          <RotateCw aria-hidden="true" />
        </button>
        <span className="glass control-pill material-count" aria-live="polite">
          {materialCount} 份材料 · {readyMaterialIds.size} 份已就绪
        </span>
      </div>
      {deletingIds && !confirmation && <p className="muted" role="status">正在删除材料…</p>}
      {loadError && <p role="alert" className="error">{loadError}</p>}
      {loading && currentMaterials.length === 0 && <Skeleton label="正在加载材料…" />}
      {!loading && !loadError && currentMaterials.length === 0 &&
        <p className="muted">还没有材料，上传后会自动显示。</p>}
      {materialCount > 0 && groups.size === 0 && <p role="status" className="muted">没有匹配的材料。</p>}
      {groups.size > 0 && <div className="materials">
        {groupLabels.map((label, index) => {
          const visible = groups.get(label);
          if (!visible) return null;
          const groupId = `${id}-group-${index}`;
          const readyIds = visible.filter(({ id, status }) => status === 'READY' && !deletingIds?.has(id)).map(({ id }) => id);
          const allSelected = readyIds.length > 0 && readyIds.every((materialId) => selected.has(materialId));
          const toggleLabel = allSelected ? '取消全选' : '全选本组';
          return <section className="material-group" key={label} aria-labelledby={groupId}>
            <header className="material-group-heading">
              <h2 id={groupId}>{label}</h2>
              <button type="button" className="material-text-action" disabled={readyIds.length === 0}
                aria-label={`${toggleLabel}：${label}`} onClick={() => select(readyIds, !allSelected)}>{toggleLabel}</button>
            </header>
            <ul className="material-list" role="list">
              {visible.map((material) => {
                const { materialType: type, title, status } = material;
                const ready = status === 'READY';
                const failed = status === 'FAILED';
                const hasExamples = ready && (type === 'LECTURE_PDF' || type === 'SLIDE');
                const canPreview = ready && (type === 'VIDEO' || isMarkdownTitle(title) || (material.pageCount ?? 0) > 0);
                const examplesOpen = examplesId === material.id;
                const examplesRegionId = `${id}-examples-${material.id}`;
                const retryState = retryStates[material.id];
                const pendingDelete = deletingIds?.has(material.id);
                const Icon = materialIcon(type);
                return <li className="material-details" key={material.id}>
                  <div className="material">
                    <Icon className="material-icon" aria-hidden="true" />
                    <div className="material-main">
                      <label className="material-choice">
                        <input type="checkbox" checked={ready && selected.has(material.id)} disabled={!ready || pendingDelete}
                          onChange={(event) => select([material.id], event.target.checked)} />
                        <span>{title}</span>
                      </label>
                      <MaterialMetadata material={material} />
                    </div>
                    <MaterialStatus material={material} />
                    <div className="material-actions">
                      {canPreview && <button type="button" className="material-text-action action-pill" aria-label={`预览：${title}`}
                        onClick={(event) => onPreviewMaterial(material, event.currentTarget)}>预览</button>}
                      {type === 'VIDEO' && <button type="button" className="material-text-action action-pill" aria-haspopup="dialog"
                        aria-label={`视频总结：${title}`} disabled={!ready}
                        onClick={(event) => onOpenSummary(material, event.currentTarget)}>查看总结</button>}
                      {hasExamples && <button type="button" className="material-text-action action-pill" aria-controls={examplesRegionId}
                        aria-expanded={examplesOpen} aria-label={`例题：${title}`}
                        onClick={() => setExamplesId(examplesOpen ? null : material.id)}>
                        <FileQuestion aria-hidden="true" />例题
                      </button>}
                      {failed && <button type="button" className="material-text-action action-pill" disabled={retryState?.pending || pendingDelete}
                        aria-label={`${retryState?.pending ? '正在重试预处理' : '重试预处理'}：${title}`}
                        onClick={() => void retry(material.id)}>{retryState?.pending ? '正在重试…' : '重试预处理'}</button>}
                      <button type="button" className="material-text-action action-pill danger-action" aria-haspopup="dialog" aria-label={`删除：${title}`}
                        disabled={deletingIds !== null || retryState?.pending}
                        onClick={(event) => openDeletion({ kind: 'single', material }, event.currentTarget)}>删除</button>
                    </div>
                    {(ready || status === 'PROCESSING') && <progress className="material-progress" max={100}
                      value={ready ? 100 : undefined} aria-hidden="true" />}
                  </div>
                  {failed && material.preprocessError && <p className="error">{material.preprocessError}</p>}
                  {failed && retryState?.error && <p role="alert" className="error">{retryState.error}</p>}
                  {hasExamples && <div className="material-examples" id={examplesRegionId} hidden={!examplesOpen}>
                    {examplesOpen && <MaterialExamples materialId={material.id} />}
                  </div>}
                </li>;
              })}
            </ul>
          </section>;
        })}
      </div>}
      <div className="material-selection">
        <span role="status" className="muted">已选 {selectedReady.length} 份材料</span>
        <button className="primary" type="button"
          disabled={selectedReady.length === 0 || busy || selectedReady.some((materialId) => deletingIds?.has(materialId))}
          onClick={() => onGenerate(selectedReady)}><Sparkles aria-hidden="true" />生成复习笔记</button>
      </div>
      {generation}
      {confirmation && <dialog ref={deleteDialog} className="material-delete-dialog" role="alertdialog"
        aria-labelledby={`${id}-delete-title`} aria-describedby={`${id}-delete-description`}
        onCancel={(event) => { event.preventDefault(); setDeleteIntent(null); }}>
        <h2 id={`${id}-delete-title`}>{confirmation.kind === 'single' ? '删除材料' : '清理失败材料'}</h2>
        <p id={`${id}-delete-description`}>
          {confirmation.kind === 'single' ? `将永久删除「${confirmation.material.title}」及相关预处理数据。`
            : `将永久删除 ${deletingIds?.size ?? deleteTargets.length} 份预处理失败的材料。`}
        </p>
        {deletingIds && <p className="muted" role="status">正在删除材料…</p>}
        <div className="material-delete-actions">
          <button ref={cancelDelete} type="button" onClick={() => setDeleteIntent(null)}>{deletingIds ? '关闭' : '取消'}</button>
          <button type="button" className="danger-action" onClick={() => void confirmDeletion()}
            disabled={deletingIds !== null || deleteTargets.length === 0 || hasActiveRetry(deleteTargets)}>确认删除</button>
        </div>
      </dialog>}
    </section>
    {history}
  </div>;
}
