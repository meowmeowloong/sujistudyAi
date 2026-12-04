import { useCallback, useEffect, useId, useLayoutEffect, useMemo, useRef, useState } from 'react';
import type { ReactNode } from 'react';
import { Check, ChevronDown, ChevronsUpDown, CircleAlert, FileQuestion, Layers, ListVideo, LoaderCircle, RotateCw, Search, Sparkles, Trash2 } from 'lucide-react';
import { deleteMaterial, getMaterial, listQuestions, prepareMaterial } from '../api';
import type { Material, MaterialType, Question } from '../api';
import { errorMessage, groupBy, materialIcon } from '../lib/formatters';
import { materialTypes, stageLabels } from '../lib/materials';
import MaterialUpload from '../MaterialUpload';
import RichText from './RichText';
import { useToast } from './Toast';
import { Skeleton } from './Ui';

type Props = {
  userId?: number;
  materials: Material[];
  loading: boolean;
  loadError: string;
  onRefresh: () => void;
  onGenerate: (ids: number[]) => void;
  busy: boolean;
  active: boolean;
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

function typeLabel(type: string) {
  return materialTypes[type as MaterialType]?.label ?? type;
}

function MaterialStatus({ material }: { material: Material }) {
  switch (material.status) {
    case 'READY':
      return <span className="badge badge-done"><Check size={13} aria-hidden="true" />预处理完成</span>;
    case 'FAILED':
      return <span className="badge badge-failed"><CircleAlert size={13} aria-hidden="true" />预处理失败</span>;
    case 'PROCESSING':
      return <span className="badge badge-active" role="status">
        <LoaderCircle size={13} aria-hidden="true" />
        {material.preprocessStage ? stageLabels[material.preprocessStage] ?? '正在预处理' : '正在排队'}
      </span>;
    default:
      return <span className="badge">{material.status === 'CREATED' ? '未完成上传' : '待处理'}</span>;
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
  userId, materials, loading, loadError, onRefresh, onGenerate, busy, active, onOpenSummary, onMaterialDeleted, isMaterialDeleted,
  history, generation,
}: Props) {
  const id = useId();
  const toast = useToast();
  const [search, setSearch] = useState('');
  const [statusFilter, setStatusFilter] = useState<StatusFilter>('ALL');
  const [expanded, setExpanded] = useState(() => new Set<string>());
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
  const knownMaterialIds = useRef<Set<number> | null>(null);
  const previousFilter = useRef({ keyword: '', statusFilter, visibleTypes: new Set<string>() });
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

  const processing = currentMaterials.some(({ status }) => status === 'PROCESSING');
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

  const expandGroups = useCallback((types: Iterable<string>) => {
    setExpanded((previous) => {
      const next = new Set(previous);
      for (const type of types) next.add(type);
      return next.size === previous.size ? previous : next;
    });
  }, []);

  useEffect(() => {
    const known = knownMaterialIds.current;
    if (!known) {
      if (!loading && !loadError) knownMaterialIds.current = new Set(materials.map(({ id }) => id));
      return;
    }
    const newTypes = new Set<string>();
    for (const { id, materialType } of materials) {
      if (!known.has(id)) newTypes.add(materialType);
      known.add(id);
    }
    if (newTypes.size > 0) expandGroups(newTypes);
  }, [materials, loading, loadError, expandGroups]);

  const receiveUpload = useCallback((material: Material) => {
    if (!receiveMaterial(material)) return;
    knownMaterialIds.current?.add(material.id);
    expandGroups([material.materialType]);
  }, [expandGroups, receiveMaterial]);

  const readyMaterialIds = new Set(currentMaterials.filter(({ status }) => status === 'READY').map(({ id }) => id));
  const selectedReady = [...selected].filter((materialId) => readyMaterialIds.has(materialId));
  const failedMaterials = currentMaterials.filter(({ status }) => status === 'FAILED');
  const keyword = search.trim().toLocaleLowerCase();
  const groups = useMemo(() => groupBy(currentMaterials, ({ materialType }) => materialType).map(([type, all]) => {
    const typeMatches = typeLabel(type).toLocaleLowerCase().includes(keyword);
    const visible = all.filter(({ title, status }) => (statusFilter === 'ALL' || status === statusFilter) &&
      (typeMatches || title.toLocaleLowerCase().includes(keyword)));
    return { type, all, visible };
  }).filter(({ visible }) => visible.length > 0), [currentMaterials, keyword, statusFilter]);
  const allExpanded = groups.every(({ type }) => expanded.has(type));

  useEffect(() => {
    const previous = previousFilter.current;
    const visibleTypes = new Set(groups.map(({ type }) => type));
    if (keyword || statusFilter === 'FAILED') {
      const changed = previous.keyword !== keyword || previous.statusFilter !== statusFilter;
      const newlyVisible = [...visibleTypes].filter((type) => changed || !previous.visibleTypes.has(type));
      if (newlyVisible.length > 0) expandGroups(newlyVisible);
    }
    previousFilter.current = { keyword, statusFilter, visibleTypes };
  }, [groups, keyword, statusFilter, expandGroups]);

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
    <div className="materials-intake">
      <MaterialUpload userId={userId} onUploaded={receiveUpload} onMaterialDeleted={handleMaterialDeleted}
        materials={currentMaterials} materialsLoaded={!loading && !loadError} isMaterialDeleted={isMaterialDeleted} />
      {history}
    </div>
    <section className="panel controls materials-panel" aria-labelledby={`${id}-heading`}>
      <h2 id={`${id}-heading`}><Layers aria-hidden="true" />选择材料</h2>
      <div className="material-toolbar">
        <label className="material-search">
          <Search aria-hidden="true" />
          <input ref={searchInput} type="search" aria-label="搜索材料" placeholder="搜索材料标题或类型" value={search}
            onChange={(event) => setSearch(event.target.value)} />
        </label>
        <button type="button" aria-label="刷新材料" title="刷新材料" disabled={loading} onClick={onRefresh}>
          <RotateCw aria-hidden="true" />
        </button>
      </div>
      {currentMaterials.length > 0 && <div className="material-toolbar material-toolbar-actions">
        <select aria-label="材料状态" value={statusFilter}
          onChange={(event) => setStatusFilter(event.target.value as StatusFilter)}>
          <option value="ALL">全部</option>
          <option value="READY">就绪</option>
          <option value="FAILED">失败</option>
        </select>
        <button type="button" disabled={groups.length === 0} onClick={() => {
          if (allExpanded) setExpanded(new Set());
          else expandGroups(groups.map(({ type }) => type));
        }}><ChevronsUpDown aria-hidden="true" />{allExpanded && groups.length > 0 ? '收起全部' : '展开全部'}</button>
        {failedMaterials.length > 0 && <button type="button" className="danger-action" aria-haspopup="dialog"
          disabled={deletingIds !== null || hasActiveRetry(failedMaterials)}
          onClick={(event) => openDeletion({ kind: 'failed' }, event.currentTarget)}>
          <Trash2 aria-hidden="true" />清理失败（{failedMaterials.length}）
        </button>}
      </div>}
      {deletingIds && !confirmation && <p className="muted" role="status">正在删除材料…</p>}
      {loadError && <p role="alert" className="error">{loadError}</p>}
      {loading && currentMaterials.length === 0 && <Skeleton label="正在加载材料…" />}
      {!loading && !loadError && currentMaterials.length === 0 &&
        <p className="muted">还没有材料，上传后会自动显示。</p>}
      {currentMaterials.length > 0 && groups.length === 0 && <p role="status" className="muted">没有匹配的材料。</p>}
      {groups.length > 0 && <div className="materials">
        {groups.map(({ type, all, visible }) => {
          const Icon = materialIcon(type);
          const label = typeLabel(type);
          const groupId = `${id}-group-${encodeURIComponent(type)}`;
          const open = expanded.has(type);
          const readyCount = all.filter(({ status }) => status === 'READY').length;
          const failedCount = all.filter(({ status }) => status === 'FAILED').length;
          const selectedCount = all.filter(({ id }) => readyMaterialIds.has(id) && selected.has(id)).length;
          const readyIds = visible.filter(({ id, status }) => status === 'READY' && !deletingIds?.has(id)).map(({ id }) => id);
          const allSelected = readyIds.length > 0 && readyIds.every((materialId) => selected.has(materialId));
          const toggleLabel = allSelected ? '取消全选' : '全选本组';
          return <section className="material-group" key={type}>
            <h3><button type="button" className="material-group-toggle" aria-expanded={open} aria-controls={groupId}
              onClick={() => setExpanded((previous) => {
                const next = new Set(previous);
                if (open) next.delete(type);
                else next.add(type);
                return next;
              })}>
              <span className="material-group-label"><Icon aria-hidden="true" /><span>{label}</span>
                <span className="muted">{all.length} 份</span></span>
              <span className="material-group-counts">
                <span className={`badge${readyCount ? ' badge-done' : ''}`}>就绪 {readyCount}</span>
                <span className={`badge${failedCount ? ' badge-failed' : ''}`}>失败 {failedCount}</span>
                <span className={`badge${selectedCount ? ' badge-active' : ''}`}>已选 {selectedCount}</span>
              </span>
              <ChevronDown aria-hidden="true" />
            </button></h3>
            <div className="material-group-body" id={groupId} hidden={!open}>
              {open && <>
                <div className="material-group-actions">
                  <button type="button" disabled={readyIds.length === 0} aria-label={`${toggleLabel}：${label}`}
                    onClick={() => select(readyIds, !allSelected)}>{toggleLabel}</button>
                </div>
                {visible.map((material) => {
                  const ready = material.status === 'READY';
                  const failed = material.status === 'FAILED';
                  const hasExamples = ready && (type === 'LECTURE_PDF' || type === 'SLIDE');
                  const examplesOpen = examplesId === material.id;
                  const examplesRegionId = `${id}-examples-${material.id}`;
                  const retryState = retryStates[material.id];
                  const pendingDelete = deletingIds?.has(material.id);
                  return <div className="material-details" key={material.id}>
                    <div className="material">
                      <label className="material-choice">
                        <input type="checkbox" checked={ready && selected.has(material.id)} disabled={!ready || pendingDelete}
                          onChange={(event) => select([material.id], event.target.checked)} />
                        <span>{material.title}</span>
                      </label>
                      <MaterialStatus material={material} />
                      <div className="material-actions">
                        {type === 'VIDEO' && <button type="button" aria-haspopup="dialog" aria-label={`视频总结：${material.title}`}
                          disabled={!ready} onClick={(event) => onOpenSummary(material, event.currentTarget)}>
                          <ListVideo aria-hidden="true" />总结
                        </button>}
                        {hasExamples && <button type="button" aria-controls={examplesRegionId} aria-expanded={examplesOpen}
                          aria-label={`例题：${material.title}`} onClick={() => setExamplesId(examplesOpen ? null : material.id)}>
                          <FileQuestion aria-hidden="true" />例题
                        </button>}
                        {failed && <button type="button" disabled={retryState?.pending || pendingDelete}
                          aria-label={`${retryState?.pending ? '正在重试预处理' : '重试预处理'}：${material.title}`}
                          onClick={() => void retry(material.id)}>
                          <RotateCw aria-hidden="true" />{retryState?.pending ? '正在重试…' : '重试预处理'}
                        </button>}
                        <button type="button" className="danger-action" aria-haspopup="dialog" aria-label={`删除：${material.title}`}
                          disabled={deletingIds !== null || retryState?.pending}
                          onClick={(event) => openDeletion({ kind: 'single', material }, event.currentTarget)}>
                          <Trash2 aria-hidden="true" />删除
                        </button>
                      </div>
                    </div>
                    {failed && material.preprocessError && <p className="error">{material.preprocessError}</p>}
                    {failed && retryState?.error && <p role="alert" className="error">{retryState.error}</p>}
                    {hasExamples && <div className="material-examples" id={examplesRegionId} hidden={!examplesOpen}>
                      {examplesOpen && <MaterialExamples materialId={material.id} />}
                    </div>}
                  </div>;
                })}
              </>}
            </div>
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
  </div>;
}
