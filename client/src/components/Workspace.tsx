import { useCallback, useEffect, useId, useLayoutEffect, useRef, useState } from 'react';
import type { MouseEvent } from 'react';
import { ArrowLeft, ArrowRight, BookOpen, Minimize2, Shield, Sparkles, UserRound } from 'lucide-react';
import { checkAppUpdate, getToken, listMaterials, listNotes, loadSamplePack, me, setToken, startRun } from '../api';
import type { Material, ModelCapability, NoteSummary, PackEvidence, PackView, UpdateCheckResult, UserProfile } from '../api';
import AssistantPanel from '../AssistantPanel';
import { assistantPath, followLink, readAssistantPath, readStudyTarget, studyPath } from '../lib/assistantLinks';
import { errorMessage, requestFailure } from '../lib/formatters';
import { readRecentRuns, readRunId, rememberRun, removeRecentRun, writeRunId } from '../lib/storage';
import { useAssistant } from '../lib/useAssistant';
import { useStudyRun } from '../lib/useStudyRun';
import AdminConsole from './AdminConsole';
import AssistantFloating from './AssistantFloating';
import FloatingRail from './FloatingRail';
import type { RailView } from './FloatingRail';
import MaterialsView from './MaterialsView';
import ModelSettings from './ModelSettings';
import NotesView from './NotesView';
import PreviewPanel from './PreviewPanel';
import type { PreviewSelection } from './PreviewPanel';
import ReviewHistory from './ReviewHistory';
import RunProgress from './RunProgress';
import ThemeToggle from './ThemeToggle';
import { useToast } from './Toast';
import { Brand, RequestNotice, Skeleton } from './Ui';
import UpdateBanner from './UpdateBanner';
import VideoSummaryModal from './VideoSummaryModal';

const DISMISSED_UPDATE_KEY = 'sujistudy.update.dismissed';

function readDismissedUpdate(): string | null {
  try {
    return window.localStorage.getItem(DISMISSED_UPDATE_KEY);
  } catch {
    return null;
  }
}

export default function Workspace({ profile, token, deployMode }: {
  profile: UserProfile;
  token: string;
  deployMode?: 'local' | 'cloud' | 'desktop';
}) {
  const [initialRun] = useState(readRunId);
  const [initialAssistant] = useState(readAssistantPath);
  const [initialTarget] = useState(() => readStudyTarget(window.location.search));
  const [assistantRoute, setAssistantRoute] = useState(initialAssistant);
  const [view, setView] = useState<Exclude<RailView, 'assistant'>>(initialRun ? 'notes' : 'materials');
  const [profileState, setProfileState] = useState(profile);
  const [adminOpen, setAdminOpen] = useState(false);
  const [bannerDismissed, setBannerDismissed] = useState(false);
  const [updateInfo, setUpdateInfo] = useState<UpdateCheckResult | null>(null);
  const [dismissedUpdate, setDismissedUpdate] = useState<string | null>(readDismissedUpdate);
  const [settings, setSettings] = useState<{ slot: ModelCapability; fromRail: boolean } | null>(null);
  const [materials, setMaterials] = useState<Material[]>([]);
  const [materialCount, setMaterialCount] = useState(0);
  const [materialsLoading, setMaterialsLoading] = useState(true);
  const [materialsError, setMaterialsError] = useState('');
  const [recent, setRecent] = useState(() => readRecentRuns(profile.id));
  const [notes, setNotes] = useState<NoteSummary[] | null>(null);
  const [notesLoading, setNotesLoading] = useState(false);
  const [notesError, setNotesError] = useState('');
  const [notesRetry, setNotesRetry] = useState(0);
  const [loadingSample, setLoadingSample] = useState(false);
  const [sampleError, setSampleError] = useState('');
  const [starting, setStarting] = useState(false);
  const [startFailure, setStartFailure] = useState<ReturnType<typeof requestFailure> | null>(null);
  const [preview, setPreview] = useState<PreviewSelection | null>(null);
  const [threePane, setThreePane] = useState(() =>
    typeof window !== 'undefined' && Boolean(window.matchMedia?.('(min-width: 1200px)').matches));
  const [videoSummary, setVideoSummary] = useState<{ material: Material; trigger: HTMLButtonElement } | null>(null);
  const [assistantFloating, setAssistantFloating] = useState(false);
  const [assistantFocus, setAssistantFocus] = useState(0);
  const [paperTarget, setPaperTarget] = useState(initialTarget.paper);
  const [citation, setCitation] = useState<{ pointId: number } | null>(() => initialTarget.pointId ? { pointId: initialTarget.pointId } : null);
  const assistantHeading = useId();
  const assistantOpener = useRef<HTMLElement | null>(null);
  const content = useRef<HTMLElement>(null);
  const heading = useRef<HTMLHeadingElement>(null);
  const urlRunId = useRef(initialRun);
  const previewTrigger = useRef<HTMLElement | null>(null);
  const focusNotes = useRef(false);
  const startRequest = useRef<symbol | null>(null);
  const materialsRequest = useRef<AbortController | null>(null);
  const deletedMaterialIds = useRef(new Set<number>());
  const quotaRequest = useRef<AbortController | null>(null);
  const notify = useToast();
  const quota = profileState.quota;
  const isAdmin = profileState.role === 'ADMIN';
  const canManageAdmin = isAdmin && deployMode !== 'desktop';
  const assistantPage = assistantRoute !== undefined;

  const replaceAssistantPath = useCallback((sessionId: string | null) => {
    if (readAssistantPath() === undefined) return;
    window.history.replaceState(window.history.state, '', assistantPath(sessionId));
    setAssistantRoute(sessionId);
  }, []);
  const assistant = useAssistant(replaceAssistantPath);
  const { activate: activateAssistant, select: selectAssistant } = assistant;

  useEffect(() => {
    if (assistantRoute === null && assistant.active.sessionId) replaceAssistantPath(assistant.active.sessionId);
  }, [assistant.active.sessionId, assistantRoute, replaceAssistantPath]);

  useEffect(() => {
    setProfileState(profile);
  }, [profile]);

  const openSettings = useCallback((event?: MouseEvent<HTMLButtonElement>, slot: ModelCapability = 'chat', fromRail = false) => {
    event?.currentTarget.focus({ preventScroll: true });
    setSettings({ slot, fromRail });
  }, []);
  const isMaterialDeleted = useCallback((id: number) => deletedMaterialIds.current.has(id), []);
  const clearPreviews = useCallback(() => {
    setPreview(null);
    setVideoSummary(null);
  }, []);

  const onLoaded = useCallback((pack: PackView, generated: boolean) => {
    const { runId, createdAt } = pack.pack;
    const title = pack.pack.title || '复习笔记';
    setRecent(rememberRun(profile.id, runId, title));
    if (generated) {
      setNotes((current) => {
        if (current === null || !createdAt) return null;
        const summary = { runId, title, updatedAt: createdAt, pointCount: pack.points.length };
        return [summary, ...current.filter((item) => item.runId !== runId)].slice(0, 50);
      });
      clearPreviews();
      setView('notes');
      focusNotes.current = true;
      notify('复习笔记已生成。', 'success');
    }
  }, [clearPreviews, notify, profile.id]);
  const { studyRun, load, updatePack } = useStudyRun(initialRun, onLoaded);

  const refreshProfile = useCallback(() => {
    if (getToken() !== token) return;
    quotaRequest.current?.abort();
    const controller = new AbortController();
    quotaRequest.current = controller;
    void me(controller.signal).then((result) => {
      if (!controller.signal.aborted) setProfileState(result);
    }).catch(() => {});
  }, [token]);

  const refreshMaterials = useCallback(() => {
    materialsRequest.current?.abort();
    const controller = new AbortController();
    materialsRequest.current = controller;
    setMaterialsLoading(true);
    void listMaterials(controller.signal).then((items) => {
      if (!controller.signal.aborted) {
        setMaterials(items.filter(({ id }) => !isMaterialDeleted(id)));
        setMaterialsError('');
      }
    }).catch((cause: unknown) => {
      if (!controller.signal.aborted) setMaterialsError(errorMessage(cause));
    }).finally(() => {
      if (!controller.signal.aborted) setMaterialsLoading(false);
    });
  }, [isMaterialDeleted]);

  const removeMaterial = useCallback((materialId: number) => {
    // 已发出的列表请求可能在删除成功后才收到旧列表。
    deletedMaterialIds.current.add(materialId);
    setMaterials((items) => items.filter(({ id }) => id !== materialId));
    setPreview((selection) => selection?.kind === 'material' && selection.material.id === materialId ? null : selection);
    setVideoSummary((summary) => summary?.material.id === materialId ? null : summary);
  }, []);

  useEffect(() => {
    refreshMaterials();
    return () => {
      materialsRequest.current?.abort();
      quotaRequest.current?.abort();
      startRequest.current = null;
    };
  }, [refreshMaterials]);

  useEffect(() => {
    const controller = new AbortController();
    void Promise.resolve().then(() => checkAppUpdate(false, controller.signal)).then((info) => {
      if (!controller.signal.aborted && info) setUpdateInfo(info);
    }).catch(() => {
      // 更新检测失败时静默忽略，不阻塞正常使用。
    });
    return () => controller.abort();
  }, []);

  const dismissUpdate = (version: string | null) => {
    if (!version) return;
    setDismissedUpdate(version);
    try {
      window.localStorage.setItem(DISMISSED_UPDATE_KEY, version);
    } catch {
      // 忽略本地存储写入异常。
    }
  };

  const restoreLocation = useCallback(() => {
    const assistantSession = readAssistantPath();
    setAssistantRoute(assistantSession);
    if (assistantSession !== undefined) {
      setAssistantFloating(false);
      setAdminOpen(false);
      if (assistantSession) selectAssistant(assistantSession);
      activateAssistant();
      return;
    }
    const id = readRunId();
    const target = id ? readStudyTarget(window.location.search) : { pointId: null, paper: null };
    setCitation(target.pointId ? { pointId: target.pointId } : null);
    setPaperTarget(target.paper);
    if (target.pointId || target.paper) {
      setView('notes');
      setAdminOpen(false);
      setAssistantFloating(false);
      clearPreviews();
    }
    if (id === urlRunId.current) return;
    urlRunId.current = id;
    if (startRequest.current) {
      startRequest.current = null;
      setStarting(false);
    }
    setStartFailure(null);
    setView(id ? 'notes' : 'materials');
    clearPreviews();
    load(id);
  }, [activateAssistant, clearPreviews, load, selectAssistant]);

  useEffect(() => {
    load(initialRun);
    if (initialAssistant !== undefined) restoreLocation();
    window.addEventListener('popstate', restoreLocation);
    return () => window.removeEventListener('popstate', restoreLocation);
  }, [initialAssistant, initialRun, load, restoreLocation]);

  useLayoutEffect(() => {
    (document.scrollingElement ?? document.documentElement).scrollTop = 0;
  }, [assistantPage, view, studyRun.id]);

  useLayoutEffect(() => {
    if (!assistantPage && view === 'notes' && focusNotes.current) {
      heading.current?.focus({ preventScroll: true });
      focusNotes.current = false;
    }
  }, [assistantPage, view, studyRun.id, studyRun.pack]);

  useLayoutEffect(() => {
    if (assistantPage) document.getElementById(assistantHeading)?.focus({ preventScroll: true });
  }, [assistantHeading, assistantPage]);

  const pack = studyRun.pack;
  const previewOpen = !assistantPage && !adminOpen
    && (preview !== null || (view === 'notes' && pack !== null && threePane));
  const shouldLoadNotes = view === 'notes' && !assistantPage && !adminOpen && !pack && !starting && !studyRun.loading;
  const currentNote = pack && (view === 'notes' || assistantPage) && !adminOpen
    ? { runId: pack.pack.runId, runTitle: pack.pack.title || '复习笔记' } : undefined;
  const boundId = assistant.active.runId;
  const contextTitle = boundId ? assistant.active.runTitle
    || (pack?.pack.runId === boundId ? pack.pack.title : null)
    || notes?.find(({ runId }) => runId === boundId)?.title
    || recent.find(({ runId }) => runId === boundId)?.title
    || '复习笔记' : null;
  const noteContext = currentNote ?? (boundId && contextTitle ? { runId: boundId, runTitle: contextTitle } : undefined);

  useEffect(() => {
    if (!shouldLoadNotes) return;
    const controller = new AbortController();
    const { signal } = controller;
    setNotesLoading(true);
    setNotesError('');
    void listNotes(signal).then((items) => {
      if (!signal.aborted) setNotes(items);
    }).catch((cause: unknown) => {
      if (signal.aborted) return;
      setNotes(null);
      setNotesError(errorMessage(cause) || '加载笔记列表失败，请重试。');
    }).finally(() => {
      if (!signal.aborted) setNotesLoading(false);
    });
    return () => controller.abort();
  }, [shouldLoadNotes, notesRetry]);

  function navigate(href: string) {
    const current = `${window.location.pathname}${window.location.search}${window.location.hash}`;
    if (current !== href) window.history.pushState(window.history.state, '', href);
    restoreLocation();
  }

  function openRun(id: string) {
    if (startRequest.current || (studyRun.generated && studyRun.loading)) return;
    navigate(studyPath(id));
    setView('notes');
    clearPreviews();
    setStartFailure(null);
    if (pack && id === studyRun.id) {
      setRecent(rememberRun(profile.id, pack.pack.runId, pack.pack.title || '复习笔记'));
      if (view === 'notes') heading.current?.focus({ preventScroll: true });
      else focusNotes.current = true;
      return;
    }
    focusNotes.current = true;
  }

  async function generate(ids: number[]) {
    if (startRequest.current || studyRun.loading || !ids.length) return;
    const request = Symbol();
    startRequest.current = request;
    setStarting(true);
    setStartFailure(null);
    try {
      const result = await startRun(ids);
      const updated = rememberRun(profile.id, result.runId, '复习笔记');
      if (getToken() === token) setRecent(updated);
      if (startRequest.current !== request) return;
      if (readAssistantPath() === undefined) window.history.pushState(window.history.state, '', studyPath(result.runId));
      urlRunId.current = result.runId;
      clearPreviews();
      setCitation(null);
      setPaperTarget(null);
      load(result.runId, true);
    } catch (cause) {
      if (startRequest.current === request) setStartFailure(requestFailure(cause));
    } finally {
      if (startRequest.current === request) {
        startRequest.current = null;
        setStarting(false);
      }
      refreshProfile();
    }
  }

  async function handleLoadSample() {
    if (loadingSample) return;
    setLoadingSample(true);
    setSampleError('');
    try {
      const summary = await loadSamplePack();
      setNotes((current) => [summary, ...(current ?? []).filter((item) => item.runId !== summary.runId)].slice(0, 50));
      refreshMaterials();
      setRecent(rememberRun(profile.id, summary.runId, summary.title));
      openRun(summary.runId);
    } catch (cause) {
      setSampleError(errorMessage(cause));
    } finally {
      setLoadingSample(false);
    }
  }

  function selectView(next: RailView) {
    if (next === 'assistant') {
      activateAssistant(currentNote);
      return;
    }
    setAdminOpen(false);
    if (assistantPage) navigate(studyPath(studyRun.id));
    if (view === next) return;
    clearPreviews();
    setView(next);
  }

  function toggleAdmin() {
    if (!canManageAdmin) {
      setAdminOpen(false);
      return;
    }
    if (assistantPage) navigate(studyPath(studyRun.id));
    if (preview?.kind === 'material') setPreview(null);
    setAdminOpen((open) => !open);
  }

  function openAssistant(trigger?: HTMLElement) {
    const active = trigger ?? document.activeElement;
    if (active instanceof HTMLElement && active !== document.body) assistantOpener.current = active;
    activateAssistant(currentNote);
    setAssistantFloating(true);
    setAssistantFocus((value) => value + 1);
  }

  function closeAssistant(restoreFocus: boolean) {
    setAssistantFloating(false);
    if (!restoreFocus) return;
    const opener = assistantOpener.current;
    if (opener?.isConnected && !opener.closest('[hidden]')) opener.focus({ preventScroll: true });
    else document.querySelector<HTMLElement>('.assistant-launcher')?.focus({ preventScroll: true });
  }

  function selectAssistantSession(sessionId: string) {
    if (assistantPage) navigate(assistantPath(sessionId));
    else selectAssistant(sessionId);
  }

  const returnToWorkspace = studyPath(studyRun.id, paperTarget ?? (citation ? { pointId: citation.pointId } : undefined));

  function selectPreview(selection: PreviewSelection, trigger?: HTMLButtonElement) {
    const active = trigger ?? document.activeElement;
    previewTrigger.current = active instanceof HTMLElement ? active : null;
    setPreview(selection);
  }

  function closePreview() {
    clearPreviews();
    setThreePane(false);
    const anchor = previewTrigger.current;
    if (anchor?.isConnected && !anchor.closest('[hidden]')) anchor.focus();
    else if (view === 'notes') heading.current?.focus();
    else content.current?.focus();
  }

  function toggleThreePane() {
    if (threePane) {
      clearPreviews();
      setThreePane(false);
    } else {
      setThreePane(true);
    }
  }

  function showEvidence(evidence: PackEvidence, pointName?: string, title?: string | null) {
    selectPreview({ kind: 'evidence', evidence, pointName, title });
  }

  function openVideoSummary(material: Material, trigger: HTMLButtonElement) {
    setVideoSummary({ material, trigger });
  }

  const openError = studyRun.failure && <div className="run-notice">
    <RequestNotice failure={studyRun.failure} onOpenSettings={openSettings} />
    {studyRun.id && studyRun.run?.run.status !== 'FAILED' && <button type="button" onClick={() => {
      load(studyRun.id, studyRun.generated);
      notify('正在重新读取复习笔记。');
    }}>重试打开</button>}
  </div>;
  const generation = <>
    <RunProgress run={starting ? null : studyRun.run} busy={starting || studyRun.loading} />
    {startFailure && <RequestNotice failure={startFailure} onOpenSettings={openSettings} />}
    {openError}
  </>;
  const localRecentIds = new Set(recent.map(({ runId }) => runId));
  const mergedHistoryItems = (() => {
    if (!pack || !notes?.length) return recent;
    const byId = new Map(recent.map((item) => [item.runId, item]));
    for (const note of notes) {
      const parsedTime = Date.parse(note.updatedAt);
      const updatedAt = Number.isNaN(parsedTime) ? (byId.get(note.runId)?.updatedAt ?? Date.now()) : parsedTime;
      const existing = byId.get(note.runId);
      byId.set(note.runId, {
        runId: note.runId,
        title: note.title || existing?.title || '复习笔记',
        updatedAt: Math.max(updatedAt, existing?.updatedAt ?? 0),
      });
    }
    return [...byId.values()].sort((a, b) => b.updatedAt - a.updatedAt);
  })();
  const history = {
    items: mergedHistoryItems,
    activeId: studyRun.id,
    disabled: starting || (studyRun.loading && studyRun.generated),
    removableIds: localRecentIds,
    onOpen: openRun,
    onRemove: (id: string) => setRecent(removeRecentRun(profile.id, id)),
  };
  const refreshHistoryNotes = useCallback(() => {
    void listNotes().then((items) => {
      setNotes(items);
    }).catch(() => {
      // 保留已有本地记录。
    });
  }, []);
  const backToNotesList = () => {
    navigate(studyPath(null));
    setView('notes');
    clearPreviews();
  };

  return <div className="app">
    <div className="workspace-aura" aria-hidden="true" />
    <a className="skip-link" href="#workspace-content">跳到主要内容</a>
    <header className="app-header">
      <div className="app-header-blur" aria-hidden="true">
        <span /><span /><span /><span /><span />
      </div>
      <div className="app-bar glass">
        <Brand />
        <div className="account-actions">
          {canManageAdmin && <button type="button" className="account-admin" aria-pressed={adminOpen} onClick={toggleAdmin}>
            <Shield aria-hidden="true" />管理后台
          </button>}
          <ThemeToggle />
          <div className="account-meta">
            <span className="account-name"><UserRound size={15} aria-hidden="true" />{profileState.username}</span>
            <span className="account-quota" aria-live="polite">
              {quota.unlimited ? '本地不限量' : `今日剩余 ${quota.remaining} ／ ${quota.limit}`}
            </span>
          </div>
        </div>
      </div>
    </header>
    <FloatingRail view={assistantPage ? 'assistant' : view} onSelectView={selectView}
      materialCount={materialCount} noteCount={notes?.length ?? recent.length}
      assistant={{
        sessions: assistant.sessions, activeId: assistant.active.sessionId, loading: assistant.loadingSessions,
        creating: assistant.creating || !!assistant.deleting,
        onSelect: (sessionId, anchor) => {
          selectAssistantSession(sessionId);
          if (!assistantPage) openAssistant(anchor);
        },
        onNew: (trigger) => {
          if (!assistantPage) openAssistant(trigger);
          void assistant.startNew();
        },
      }}
      isAdmin={canManageAdmin} adminOpen={adminOpen} onToggleAdmin={toggleAdmin}
      keepOpen={settings?.fromRail} onOpenSettings={(event) => openSettings(event, 'chat', true)} onLogout={() => {
        writeRunId(null, 'replace');
        setToken(null);
      }} />
    <ModelSettings open={settings !== null} initialSlot={settings?.slot} quotaLimit={quota.limit} quotaUnlimited={!!quota.unlimited}
      deployMode={deployMode} updateInfo={updateInfo} onUpdateInfoChange={setUpdateInfo}
      onDismiss={() => setSettings(null)} onConfigChanged={refreshProfile} />

    <main id="workspace-content" ref={content} tabIndex={-1}
      className={`workbench paper-bg workbench--${assistantPage ? 'assistant' : adminOpen ? 'admin' : view}${previewOpen ? ' has-preview' : ''}`}>
      {assistantPage && <section className="assistant-page glass" aria-labelledby={assistantHeading}>
        <AssistantPanel assistant={assistant} headingId={assistantHeading} contextTitle={contextTitle} note={noteContext} fullPage
          onSelect={selectAssistantSession} onNavigate={navigate} headerActions={<>
            <a className="assistant-icon-action" href={returnToWorkspace} title="切换为浮窗" aria-label="切换为浮窗"
              onClick={(event) => followLink(event, (href) => {
                navigate(href);
                openAssistant();
              })}><Minimize2 size={17} aria-hidden="true" /></a>
            <a className="assistant-icon-action" href={returnToWorkspace} onClick={(event) => followLink(event, navigate)}>
              <ArrowLeft size={17} aria-hidden="true" />返回工作区
            </a>
          </>} />
      </section>}
      {!assistantPage && adminOpen && canManageAdmin && (
        <div className="workspace-sheet glass">
          <AdminConsole
            currentUserId={profileState.id}
            onBack={() => setAdminOpen(false)}
            onSystemChanged={refreshProfile}
          />
        </div>
      )}
      <div className="workspace-body glass" hidden={(canManageAdmin && adminOpen) || assistantPage}>
        {updateInfo?.hasUpdate && updateInfo.latestVersion && dismissedUpdate !== updateInfo.latestVersion && (
          <UpdateBanner update={updateInfo} deployMode={deployMode}
            onDismiss={() => dismissUpdate(updateInfo.latestVersion)} />
        )}
        {profileState.hasChatModel === false && !bannerDismissed && (
          <div className="model-banner" role="status">
            <div className="model-banner-text">
              <Sparkles size={17} aria-hidden="true" />
              <span>尚未配置文本对话模型，请先在「模型设置」中填写接口地址与 API Key 后再生成复习笔记或模拟卷。</span>
            </div>
            <div className="model-banner-actions">
              <button type="button" className="primary button-small" onClick={(event) => openSettings(event, 'chat')}>
                前往配置
              </button>
              <button type="button" className="quiet button-small" aria-label="忽略未配置模型提示"
                onClick={() => setBannerDismissed(true)}>
                忽略
              </button>
            </div>
          </div>
        )}
        <div hidden={view !== 'materials'}>
          <MaterialsView userId={profileState.id} materials={materials} loading={materialsLoading} loadError={materialsError}
            deployMode={deployMode}
            onRefresh={refreshMaterials} onCountChange={setMaterialCount} onGenerate={(ids) => void generate(ids)} busy={starting || studyRun.loading}
            active={!assistantPage && !adminOpen && view === 'materials'}
            onPreviewMaterial={(material, trigger) => selectPreview({ kind: 'material', material }, trigger)}
            onFilterChange={() => setPreview(null)} onOpenSettings={openSettings}
            onOpenSummary={openVideoSummary} onMaterialDeleted={removeMaterial}
            isMaterialDeleted={isMaterialDeleted} history={<ReviewHistory {...history} />} generation={generation} />
        </div>
        <div hidden={view !== 'notes'} className="notes-workspace">
          <header className="workspace-heading notes-heading">
            <div className="heading-pill glass notes-heading-title">
              {pack && <p className="workspace-label">复习笔记</p>}
              <h1 ref={heading} tabIndex={-1}>{pack?.pack.title || '复习笔记'}</h1>
            </div>
            <ReviewHistory {...history} compact
              onBackToList={pack ? backToNotesList : undefined}
              onOpenHistory={pack ? refreshHistoryNotes : undefined} />
          </header>
          {pack ? <NotesView key={pack.pack.runId} pack={pack} active={!assistantPage && !adminOpen && view === 'notes'}
            preview={preview?.kind === 'evidence' ? preview.evidence : null} citation={citation} onPreview={showEvidence}
            paperTarget={paperTarget} materials={materials} threePane={threePane} onToggleThreePane={toggleThreePane}
            onPackUpdated={updatePack} onAsk={(text) => {
              if (!currentNote) return;
              assistant.prepareDraft(currentNote, text);
              openAssistant();
            }} onOpenSettings={openSettings} onQuotaChanged={refreshProfile} />
            : starting || studyRun.loading ? <>
              <Skeleton label={starting || studyRun.generated ? '正在生成复习笔记…' : '正在加载复习笔记…'} />
              {(starting || studyRun.generated || studyRun.run) && <RunProgress run={studyRun.run} busy />}
            </> : <>
              {openError}
              {notesError && <div className="run-notice">
                <p className="error" role="alert">{notesError}</p>
                <button type="button" onClick={() => setNotesRetry((retry) => retry + 1)}>重试</button>
              </div>}
              {notesLoading && !notes?.length ? <Skeleton label="正在加载笔记列表…" />
                : notes?.length ? <ul className="notes-list" role="list" aria-label="复习笔记列表">
                  {notes.map(({ runId, title, updatedAt, pointCount }) => <li key={runId}>
                    <button type="button" onClick={() => openRun(runId)}>
                      <strong>{title}</strong>
                      <span className="notes-list-meta">
                        <span>更新于 <time dateTime={updatedAt}>
                          {new Date(updatedAt).toLocaleString('zh-CN', { hour12: false })}
                        </time></span>
                        <span>{pointCount} 个考点</span>
                      </span>
                    </button>
                  </li>)}
                </ul> : <section className="panel notes-empty">
                  <BookOpen size={30} aria-hidden="true" />
                  <p>打开一份最近的复习笔记，或从材料库生成新笔记。</p>
                  {sampleError && <p className="error" role="alert">{sampleError}</p>}
                  <div className="notes-empty-actions">
                    <button type="button" onClick={() => selectView('materials')}>
                      前往材料库<ArrowRight size={16} aria-hidden="true" />
                    </button>
                    <button type="button" className="primary" disabled={loadingSample}
                      onClick={() => void handleLoadSample()}>
                      {loadingSample ? '正在载入示例包…' : '载入示例课程包（免额度体验）'}
                    </button>
                  </div>
                </section>}
            </>}
        </div>
      </div>
      {previewOpen && <PreviewPanel selection={preview} onClose={closePreview} onOpenSummary={openVideoSummary} />}
    </main>
    <AssistantFloating assistant={assistant} open={!assistantPage && assistantFloating} showTrigger={!assistantPage}
      contextTitle={contextTitle} note={noteContext} focusKey={assistantFocus} onOpen={openAssistant} onClose={closeAssistant}
      onSelect={selectAssistantSession} onNavigate={navigate} />
    {videoSummary && <VideoSummaryModal key={videoSummary.material.id} {...videoSummary} fallbackFocus={content}
      onClose={() => setVideoSummary(null)} />}
  </div>;
}
