import { useEffect, useId, useLayoutEffect, useRef, useState } from 'react';
import type { KeyboardEvent } from 'react';
import { GlassSelect } from './GlassSelect';
import {
  CheckCircle2, ChevronDown, ChevronRight, CircleAlert, Eye, EyeOff, LoaderCircle, RefreshCw, Settings2, Sparkles, X,
} from 'lucide-react';
import {
  checkAppUpdate,
  claimDesktopTrial,
  deleteModelSlotConfig,
  getDesktopFfmpegStatus,
  getDesktopStatus,
  getLlmConfig,
  installDesktopFfmpeg,
  listModelSlotModels,
  saveModelSlotConfig,
  testModelSlotConfig,
} from '../api';
import type {
  DesktopStatus, FfmpegStatus, ModelCapability, ModelConnectivityResult, ModelSlotPayload, UpdateCheckResult,
} from '../api';
import { safeReleaseUrl } from './UpdateBanner';
import { errorMessage } from '../lib/formatters';
import {
  emptyModelSlot,
  findPresetByBaseUrl,
  modelCapabilities,
  modelProviderPresets,
  readUserModelSlots,
} from '../lib/models';
import type { NormalizedModelSlots } from '../lib/models';

type Action = 'test' | 'save' | 'delete' | 'applyAll';
type Feedback = { kind: 'success' | 'error'; message: string } | { kind: 'probe'; result: ModelConnectivityResult };

export default function ModelSettings({
  open = true, initialSlot = 'chat', deployMode, quotaLimit, quotaUnlimited, updateInfo, onUpdateInfoChange,
  onDismiss, onConfigChanged,
}: {
  open?: boolean;
  initialSlot?: ModelCapability;
  deployMode?: 'local' | 'cloud' | 'desktop';
  quotaLimit: number;
  quotaUnlimited?: boolean;
  updateInfo?: UpdateCheckResult | null;
  onUpdateInfoChange?: (info: UpdateCheckResult) => void;
  onDismiss: () => void;
  onConfigChanged?: () => void;
}) {
  const id = useId();
  const dialogRef = useRef<HTMLDialogElement>(null);
  const closeButton = useRef<HTMLButtonElement>(null);
  const closeDialog = useRef<(() => void) | null>(null);
  const operating = useRef(false);
  const selectionVersion = useRef(0);
  const [slots, setSlots] = useState<NormalizedModelSlots | null>(null);
  const [active, setActive] = useState<ModelCapability>(initialSlot);
  const [advancedOpen, setAdvancedOpen] = useState(initialSlot !== 'chat');
  const [draft, setDraft] = useState<Partial<ModelSlotPayload>>({});
  const [showApiKey, setShowApiKey] = useState(false);
  const [fetchedModels, setFetchedModels] = useState<string[] | null>(null);
  const [manualModelMode, setManualModelMode] = useState(false);
  const [fetchingModels, setFetchingModels] = useState(false);
  const [pending, setPending] = useState<{ action: Action; slot: ModelCapability } | null>(null);
  const [feedback, setFeedback] = useState<Feedback | null>(null);
  const [desktopStatus, setDesktopStatus] = useState<DesktopStatus | null>(null);
  const [ffmpegStatus, setFfmpegStatus] = useState<FfmpegStatus | null>(null);
  const [desktopPending, setDesktopPending] = useState<'claim' | 'install' | null>(null);
  const [desktopFeedback, setDesktopFeedback] = useState<{ kind: 'success' | 'error'; message: string } | null>(null);
  const [localUpdate, setLocalUpdate] = useState<UpdateCheckResult | null>(updateInfo ?? null);
  const [checkingUpdate, setCheckingUpdate] = useState(false);
  const [updateError, setUpdateError] = useState<string | null>(null);
  const currentUpdate = localUpdate ?? updateInfo ?? null;
  const slot = slots?.[active];
  const busy = pending !== null;
  const activeAction = pending?.slot === active ? pending.action : null;
  const fields: ModelSlotPayload = {
    baseUrl: draft.baseUrl ?? slot?.baseUrl ?? '',
    model: draft.model ?? slot?.model ?? '',
    apiKey: draft.apiKey ?? '',
  };
  const currentPreset = findPresetByBaseUrl(fields.baseUrl);
  const multiCapabilityPreset = currentPreset.id !== 'custom' && Object.keys(currentPreset.models).length > 1;

  useLayoutEffect(() => {
    if (!open) return;
    const dialog = dialogRef.current;
    if (!dialog) return;
    const trigger = document.activeElement;
    dialog.showModal();
    closeButton.current?.focus({ preventScroll: true });
    function close() {
      if (!dialog?.open) return;
      dialog.close();
      if (trigger instanceof HTMLElement && trigger.isConnected) trigger.focus({ preventScroll: true });
    }
    closeDialog.current = close;
    return close;
  }, [open]);

  useEffect(() => {
    if (!open || operating.current) return;
    const controller = new AbortController();
    setActive(initialSlot);
    setAdvancedOpen(initialSlot !== 'chat');
    setSlots(null);
    setFetchedModels(null);
    setManualModelMode(false);
    void getLlmConfig(controller.signal).then((result) => {
      if (!controller.signal.aborted) setSlots(readUserModelSlots(result));
    }).catch((cause: unknown) => {
      if (!controller.signal.aborted) setFeedback({ kind: 'error', message: errorMessage(cause) });
    });
    return () => controller.abort();
  }, [open, initialSlot]);

  useEffect(() => {
    if (!open || deployMode !== 'desktop') return;
    const controller = new AbortController();
    setDesktopFeedback(null);
    void Promise.resolve().then(() => getDesktopStatus(controller.signal)).then((status) => {
      if (controller.signal.aborted) return;
      setDesktopStatus(status ?? null);
      if (status?.ffmpeg) {
        setFfmpegStatus(status.ffmpeg);
        return;
      }
      void Promise.resolve().then(() => getDesktopFfmpegStatus(controller.signal)).then((ffmpeg) => {
        if (!controller.signal.aborted) setFfmpegStatus(ffmpeg ?? null);
      }).catch((cause: unknown) => {
        if (!controller.signal.aborted) {
          setDesktopFeedback({ kind: 'error', message: errorMessage(cause) || '读取 FFmpeg 状态失败。' });
        }
      });
    }).catch((cause: unknown) => {
      if (controller.signal.aborted) return;
      void Promise.resolve().then(() => getDesktopFfmpegStatus(controller.signal)).then((ffmpeg) => {
        if (!controller.signal.aborted) setFfmpegStatus(ffmpeg ?? null);
      }).catch(() => {
        if (!controller.signal.aborted) {
          setDesktopFeedback({ kind: 'error', message: errorMessage(cause) || '读取桌面端状态失败。' });
        }
      });
    });
    return () => controller.abort();
  }, [open, deployMode]);

  async function claimDesktopTrialFromSettings() {
    if (desktopPending) return;
    setDesktopPending('claim');
    setDesktopFeedback(null);
    try {
      const result = await claimDesktopTrial();
      if (result?.status) {
        setDesktopStatus(result.status);
      } else if (result) {
        setDesktopStatus((previous) => previous ? {
          ...previous,
          usingTrialGateway: result.usingTrialGateway,
          modelsConfigured: result.modelsConfigured,
          trialRemainingUnits: result.remainingUnits,
          trialLimitUnits: result.limitUnits,
        } : previous);
      }
      setDesktopFeedback({
        kind: 'success',
        message: `已领取免费体验额度：剩余 ${result?.remainingUnits ?? 0} ／ ${result?.limitUnits ?? 0}，模型槽位已就绪。`,
      });
      onConfigChanged?.();
      try {
        const latestConfig = await getLlmConfig();
        if (dialogRef.current?.open) {
          setSlots(readUserModelSlots(latestConfig));
          setDraft({});
        }
      } catch (cause) {
        if (dialogRef.current?.open) {
          setDesktopFeedback({
            kind: 'success',
            message: `已领取免费体验额度：剩余 ${result?.remainingUnits ?? 0} ／ ${result?.limitUnits ?? 0}，模型槽位已就绪；槽位列表刷新失败，请关闭后重试。`,
          });
        }
        console.warn('刷新模型槽位失败', cause);
      }
    } catch (cause) {
      setDesktopFeedback({ kind: 'error', message: errorMessage(cause) || '领取免费体验失败，请稍后重试。' });
    } finally {
      setDesktopPending(null);
    }
  }

  useEffect(() => {
    if (updateInfo) setLocalUpdate(updateInfo);
  }, [updateInfo]);

  async function runUpdateCheck() {
    if (checkingUpdate) return;
    setCheckingUpdate(true);
    setUpdateError(null);
    try {
      const result = await checkAppUpdate(true);
      setLocalUpdate(result);
      onUpdateInfoChange?.(result);
    } catch (cause) {
      setUpdateError(errorMessage(cause) || '检查更新失败，请稍后重试。');
    } finally {
      setCheckingUpdate(false);
    }
  }

  async function installDesktopFfmpegFromSettings() {
    if (desktopPending) return;
    setDesktopPending('install');
    setDesktopFeedback(null);
    try {
      const status = await installDesktopFfmpeg();
      if (status) setFfmpegStatus(status);
      setDesktopFeedback({
        kind: 'success',
        message: status?.available ? 'FFmpeg 安装完成，已就绪。' : 'FFmpeg 安装请求已完成，请查看体检状态。',
      });
    } catch (cause) {
      setDesktopFeedback({ kind: 'error', message: errorMessage(cause) || 'FFmpeg 安装失败，请稍后重试。' });
    } finally {
      setDesktopPending(null);
    }
  }

  function dismiss() {
    selectionVersion.current += 1;
    setActive(initialSlot);
    setAdvancedOpen(initialSlot !== 'chat');
    setDraft({});
    setShowApiKey(false);
    setFetchedModels(null);
    setManualModelMode(false);
    setFeedback(null);
    closeDialog.current?.();
    onDismiss();
  }

  function select(next: ModelCapability) {
    if (next === active) return;
    selectionVersion.current += 1;
    setActive(next);
    if (next !== 'chat') setAdvancedOpen(true);
    setDraft({});
    setFetchedModels(null);
    setManualModelMode(false);
    setFeedback(null);
  }

  function onTabKeyDown(event: KeyboardEvent<HTMLDivElement>) {
    const visibleCaps = advancedOpen ? modelCapabilities : modelCapabilities.filter((c) => c.slot === 'chat');
    const count = visibleCaps.length;
    const index = visibleCaps.findIndex(({ slot: capability }) => capability === active);
    let next: number;
    switch (event.key) {
      case 'ArrowLeft': next = (index + count - 1) % count; break;
      case 'ArrowRight': next = (index + 1) % count; break;
      case 'Home': next = 0; break;
      case 'End': next = count - 1; break;
      default: return;
    }
    event.preventDefault();
    select(visibleCaps[next].slot);
    event.currentTarget.querySelectorAll<HTMLButtonElement>('[role="tab"]')[next]?.focus();
  }

  function edit(field: keyof ModelSlotPayload, value: string) {
    setDraft((current) => ({ ...current, [field]: value }));
    if (field === 'baseUrl') {
      setFetchedModels(null);
      setManualModelMode(false);
    }
    setFeedback(null);
  }

  function selectPreset(presetId: string) {
    const preset = modelProviderPresets.find((item) => item.id === presetId);
    if (!preset || preset.id === 'custom') return;
    setDraft((current) => ({
      ...current,
      baseUrl: preset.baseUrl,
      model: preset.models[active] ?? current.model ?? slot?.model ?? '',
    }));
    setFetchedModels(null);
    setManualModelMode(false);
    setFeedback(null);
  }

  async function fetchModels() {
    if (busy || fetchingModels || !fields.baseUrl.trim()) return;
    setFetchingModels(true);
    setFeedback(null);
    const version = selectionVersion.current;
    try {
      const result = await listModelSlotModels({
        capability: active,
        baseUrl: fields.baseUrl.trim(),
        apiKey: fields.apiKey.trim() || undefined,
      });
      if (!dialogRef.current?.open || selectionVersion.current !== version) return;
      if (result.ok && result.models.length > 0) {
        setFetchedModels(result.models);
        setManualModelMode(false);
        if (!fields.model.trim()) {
          setDraft((current) => ({ ...current, model: result.models[0] }));
        }
        setFeedback({ kind: 'success', message: `已拉取 ${result.models.length} 个可用模型。` });
      } else {
        setFetchedModels(null);
        setManualModelMode(true);
        setFeedback({ kind: 'error', message: result.message || '未能获取到可用模型列表，请手动输入模型名称。' });
      }
    } catch (cause) {
      if (dialogRef.current?.open && selectionVersion.current === version) {
        setFetchedModels(null);
        setManualModelMode(true);
        setFeedback({ kind: 'error', message: errorMessage(cause) });
      }
    } finally {
      if (dialogRef.current) setFetchingModels(false);
    }
  }

  async function applyPresetToAll() {
    if (!multiCapabilityPreset || operating.current) return;
    const apiKey = fields.apiKey.trim();
    if (!apiKey) {
      setFeedback({ kind: 'error', message: '请先填写 API Key，再一键应用到其他能力。' });
      return;
    }
    const targetCaps = (Object.keys(currentPreset.models) as ModelCapability[]).filter(
      (cap) => Boolean(currentPreset.models[cap]),
    );
    if (targetCaps.length === 0) return;

    const targetSlot = active;
    operating.current = true;
    setPending({ action: 'applyAll', slot: targetSlot });
    setFeedback(null);
    const version = selectionVersion.current;

    try {
      let latestSlots: NormalizedModelSlots | null = slots;
      for (const cap of targetCaps) {
        const modelName = cap === active && fields.model.trim() ? fields.model.trim() : currentPreset.models[cap]!;
        const res = await saveModelSlotConfig(cap, {
          baseUrl: currentPreset.baseUrl,
          model: modelName,
          apiKey,
        });
        latestSlots = readUserModelSlots(res);
      }
      if (dialogRef.current && latestSlots) setSlots(latestSlots);
      if (dialogRef.current && selectionVersion.current === version) setDraft({});
      onConfigChanged?.();
      if (dialogRef.current?.open && selectionVersion.current === version) {
        setFeedback({ kind: 'success', message: `已将 ${currentPreset.name} 一键应用到 ${targetCaps.length} 个能力。` });
      }
    } catch (cause) {
      if (dialogRef.current?.open && selectionVersion.current === version) {
        setFeedback({ kind: 'error', message: errorMessage(cause) });
      }
    } finally {
      operating.current = false;
      if (dialogRef.current) setPending(null);
    }
  }

  async function run(action: 'test' | 'save' | 'delete') {
    if (!slot || operating.current || (action === 'delete' && !slot.configured)) return;
    const targetSlot = active;
    operating.current = true;
    setPending({ action, slot: targetSlot });
    setFeedback(null);
    const version = selectionVersion.current;
    function show(result: Feedback) {
      if (dialogRef.current?.open && selectionVersion.current === version) setFeedback(result);
    }

    try {
      const payload = { baseUrl: fields.baseUrl.trim(), model: fields.model.trim(), apiKey: fields.apiKey.trim() };
      if (action === 'test') {
        const result = await testModelSlotConfig(targetSlot, payload);
        show({ kind: 'probe', result });
        return;
      }

      if (action === 'save') {
        const result = await saveModelSlotConfig(targetSlot, payload);
        if (dialogRef.current) setSlots(readUserModelSlots(result));
      } else {
        await deleteModelSlotConfig(targetSlot);
        if (dialogRef.current) setSlots((current) => current && { ...current, [targetSlot]: emptyModelSlot });
      }
      if (dialogRef.current && selectionVersion.current === version) setDraft({});
      onConfigChanged?.();

      if (action === 'delete' && dialogRef.current) {
        try {
          const result = await getLlmConfig();
          if (dialogRef.current) setSlots(readUserModelSlots(result));
        } catch (cause) {
          show({ kind: 'error', message: `已恢复系统默认。重新读取配置失败：${errorMessage(cause)}` });
          return;
        }
      }
      show({ kind: 'success', message: action === 'save' ? '已保存模型设置。' : '已恢复系统默认。' });
    } catch (cause) {
      show({ kind: 'error', message: errorMessage(cause) });
    } finally {
      operating.current = false;
      if (dialogRef.current) setPending(null);
    }
  }

  const failed = feedback?.kind === 'error' || (feedback?.kind === 'probe' && !feedback.result.ok);
  const formId = `${id}-${active}`;
  const visibleCapabilities = advancedOpen
    ? modelCapabilities
    : modelCapabilities.filter((item) => item.slot === 'chat');
  const showModelSelect = Boolean(fetchedModels && fetchedModels.length > 0 && !manualModelMode);

  return <dialog ref={dialogRef} className="panel model-settings" aria-labelledby={`${id}-title`}
    aria-describedby={`${id}-quota`} onCancel={(event) => { event.preventDefault(); dismiss(); }}>
    <div className="settings-header">
      <h2 id={`${id}-title`}><Settings2 size={20} aria-hidden="true" />模型设置</h2>
      <button type="button" className="icon-button quiet" ref={closeButton} aria-label="关闭模型设置"
        onClick={dismiss}><X size={18} aria-hidden="true" /></button>
    </div>
    <p id={`${id}-quota`} className="muted">{quotaUnlimited
      ? '本地部署模式不限制每日使用次数；可按需为各能力单独配置自定义模型与 API Key，未配置时自动使用系统默认。'
      : `每日 ${quotaLimit} 次免费额度用于生成复习笔记、生成模拟卷和 AI 补充；填写自己的文本对话 API Key 后可不受每日次数限制。`}</p>
    {deployMode === 'desktop' && (
      <section className="settings-desktop glass" aria-labelledby={`${id}-desktop-title`}>
        <h3 id={`${id}-desktop-title`}><Sparkles size={16} aria-hidden="true" />桌面模型快捷配置与依赖</h3>
        <p className="muted">
          {desktopStatus?.usingTrialGateway
            ? `当前使用公益体验网关 · 剩余 ${desktopStatus.trialRemainingUnits} ／ ${desktopStatus.trialLimitUnits}`
            : desktopStatus
              ? (desktopStatus.modelsConfigured ? '模型配置已就绪，可一键领取免费体验或填入个人 Key。' : '尚未配置模型，可一键领取免费体验或前往官网申请个人 Key。')
              : '正在读取桌面端状态…'}
        </p>
        <div className="settings-desktop-links">
          <a href="https://cloud.siliconflow.cn/i/HJEAkClz" target="_blank" rel="noreferrer">硅基流动免费额度</a>
          <a href="https://www.bigmodel.cn/invite?icode=aMyt%2BDprP9b1VdaQmZMFfJmwcr074zMJTpgMb8zZZvg%3D" target="_blank" rel="noreferrer">智谱 AI 免费额度</a>
        </div>
        <div className="settings-desktop-actions">
          <button type="button" disabled={desktopPending !== null} onClick={() => void claimDesktopTrialFromSettings()}>
            {desktopPending === 'claim'
              ? <LoaderCircle size={16} aria-hidden="true" className="spin" />
              : <Sparkles size={16} aria-hidden="true" />}
            {desktopPending === 'claim' ? '正在领取…' : '一键领取免费体验'}
          </button>
          <span className={`badge ${ffmpegStatus ? (ffmpegStatus.available ? 'badge-done' : 'badge-pending') : ''}`}>
            {ffmpegStatus ? (ffmpegStatus.available ? 'FFmpeg 已就绪' : 'FFmpeg 未就绪') : '正在读取 FFmpeg 状态'}
          </span>
          {(!ffmpegStatus || !ffmpegStatus.available) && (
            <button type="button" disabled={desktopPending !== null}
              onClick={() => void installDesktopFfmpegFromSettings()}>
              {desktopPending === 'install'
                ? <LoaderCircle size={16} aria-hidden="true" className="spin" />
                : <RefreshCw size={16} aria-hidden="true" />}
              {desktopPending === 'install' ? '正在安装 FFmpeg…' : '一键安装 FFmpeg'}
            </button>
          )}
        </div>
        {desktopFeedback && (
          <div className={`settings-probe ${desktopFeedback.kind === 'error' ? 'settings-probe-error' : 'settings-probe-success'}`}
            role={desktopFeedback.kind === 'error' ? 'alert' : 'status'}>
            {desktopFeedback.kind === 'error'
              ? <CircleAlert size={16} aria-hidden="true" />
              : <CheckCircle2 size={16} aria-hidden="true" />}
            <span>{desktopFeedback.message}</span>
          </div>
        )}
      </section>
    )}
    {!slots && !feedback && <p role="status">正在加载模型设置…</p>}
    {slots && <>
      <div className="settings-tabs" role="tablist" aria-label="模型能力" onKeyDown={onTabKeyDown}>
        {visibleCapabilities.map(({ slot: capability, title, description }) => {
          const tabId = `${id}-${capability}`;
          const configured = slots[capability].configured;
          return <button key={capability} type="button" className="settings-tab" role="tab" id={`${tabId}-tab`}
            aria-label={title} aria-selected={capability === active} aria-controls={`${tabId}-panel`}
            aria-describedby={`${tabId}-description ${tabId}-status`} tabIndex={capability === active ? 0 : -1}
            onClick={() => select(capability)}>
            <span>{title}</span>
            <span className="settings-tab-description" id={`${tabId}-description`}>{description}</span>
            <span className={`badge settings-slot-badge${configured ? ' badge-done' : ''}`} id={`${tabId}-status`}>
              {configured ? '已自定义' : '系统默认'}
            </span>
          </button>;
        })}
      </div>
      <div style={{ marginBottom: '0.75rem' }}>
        <button type="button" className="quiet" aria-expanded={advancedOpen}
          onClick={() => setAdvancedOpen((prev) => !prev)}
          style={{ display: 'inline-flex', alignItems: 'center', gap: '0.25rem', fontSize: '0.875rem' }}>
          {advancedOpen ? <ChevronDown size={16} aria-hidden="true" /> : <ChevronRight size={16} aria-hidden="true" />}
          高级能力（可选：语音转写、视觉识别、向量嵌入）
        </button>
      </div>
      {modelCapabilities.map(({ slot: capability }) => <div key={capability} role="tabpanel" id={`${id}-${capability}-panel`}
        aria-labelledby={`${id}-${capability}-tab`} hidden={capability !== active}>
        {capability === active && slot && <form className="account-form settings-form" method="post" autoComplete="off"
          onSubmit={(event) => { event.preventDefault(); void run('save'); }}>
          <label htmlFor={`${formId}-preset`}>平台预设</label>
          <GlassSelect
            id={`${formId}-preset`}
            aria-label="平台预设"
            value={currentPreset.id}
            disabled={busy}
            options={modelProviderPresets.map((preset) => ({ value: preset.id, label: preset.name }))}
            onChange={(value) => selectPreset(value)}
          />
          <p className="muted" style={{ marginTop: '-0.25rem', fontSize: '0.85rem' }}>
            {currentPreset.freeTierHint}
            {currentPreset.keyUrl && <>
              {' '}
              <a href={currentPreset.keyUrl} target="_blank" rel="noreferrer">获取 Key</a>
            </>}
          </p>

          <label htmlFor={`${formId}-base-url`}>模型地址</label>
          <input id={`${formId}-base-url`} name="baseUrl" type="url" value={fields.baseUrl} required readOnly={busy}
            onChange={(event) => edit('baseUrl', event.target.value)} />

          <label htmlFor={`${formId}-api-key`}>API Key</label>
          <div style={{ display: 'flex', gap: '0.5rem', alignItems: 'center' }}>
            <input id={`${formId}-api-key`} name="apiKey" type={showApiKey ? 'text' : 'password'} autoComplete="off"
              value={fields.apiKey} placeholder={slot.keyMask ?? undefined}
              aria-describedby={slot.configured ? `${formId}-key-help` : undefined}
              required={!slot.configured} readOnly={busy} style={{ flex: 1 }}
              onChange={(event) => edit('apiKey', event.target.value)}
              onPaste={(event) => {
                const pasted = event.clipboardData.getData('text');
                if (pasted !== pasted.trim()) {
                  event.preventDefault();
                  edit('apiKey', pasted.trim());
                }
              }} />
            <button type="button" className="icon-button quiet"
              aria-label={showApiKey ? '隐藏 API Key' : '显示 API Key'}
              onClick={() => setShowApiKey((prev) => !prev)}>
              {showApiKey ? <EyeOff size={16} aria-hidden="true" /> : <Eye size={16} aria-hidden="true" />}
            </button>
          </div>
          {slot.configured && <p className="muted" id={`${formId}-key-help`}>留空可保留已保存的 API Key。</p>}

          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '0.5rem' }}>
            <label htmlFor={`${formId}-model`}>模型名称</label>
            <div style={{ display: 'inline-flex', gap: '0.5rem' }}>
              {fetchedModels && fetchedModels.length > 0 && (
                <button type="button" className="quiet" style={{ fontSize: '0.8rem' }}
                  onClick={() => setManualModelMode((prev) => !prev)}>
                  {manualModelMode ? '选择已拉取模型' : '手动输入'}
                </button>
              )}
              <button type="button" className="quiet" style={{ fontSize: '0.8rem', display: 'inline-flex', alignItems: 'center', gap: '0.25rem' }}
                aria-disabled={busy || fetchingModels || !fields.baseUrl.trim()}
                onClick={() => void fetchModels()}>
                <RefreshCw size={14} aria-hidden="true" />
                {fetchingModels ? '拉取中…' : '拉取模型列表'}
              </button>
            </div>
          </div>
          {showModelSelect ? (
            <GlassSelect
              id={`${formId}-model`}
              name="model"
              aria-label="模型名称"
              value={fields.model}
              disabled={busy}
              options={[
                ...(fields.model && !fetchedModels!.includes(fields.model)
                  ? [{ value: fields.model, label: fields.model }]
                  : []),
                ...fetchedModels!.map((m) => ({ value: m, label: m })),
              ]}
              onChange={(value) => edit('model', value)}
            />
          ) : (
            <input id={`${formId}-model`} name="model" value={fields.model} required readOnly={busy}
              onChange={(event) => edit('model', event.target.value)} />
          )}

          {multiCapabilityPreset && (
            <div>
              <button type="button" className="quiet" aria-disabled={busy}
                onClick={() => void applyPresetToAll()}>
                {activeAction === 'applyAll' ? '正在应用…' : '将当前平台与 API Key 一键应用到其他支持的能力'}
              </button>
            </div>
          )}

          <div className="account-actions">
            <button type="button" aria-disabled={busy}
              onClick={(event) => { if (!operating.current && event.currentTarget.form?.reportValidity()) void run('test'); }}>
              {activeAction === 'test' ? '正在测试…' : '测试连接'}
            </button>
            <button type="submit" className="primary" aria-disabled={busy}>
              {activeAction === 'save' ? '正在保存…' : '保存配置'}
            </button>
            <button type="button" aria-disabled={busy || !slot.configured} onClick={() => void run('delete')}>
              {activeAction === 'delete' ? '正在恢复…' : '恢复默认'}
            </button>
          </div>
        </form>}
      </div>)}
    </>}
    {feedback && <div className={`settings-probe ${failed ? 'settings-probe-error' : 'settings-probe-success'}`}
      role={failed ? 'alert' : 'status'}>
      {feedback.kind === 'probe' ? <>
        <div className="settings-probe-heading">
          <strong>{feedback.result.ok ? '连接成功' : '连接失败'}</strong>
          <span>{feedback.result.latencyMs} ms</span>
        </div>
        <p>{feedback.result.message}</p>
      </> : feedback.message}
    </div>}
    <section className="settings-desktop settings-update glass" aria-labelledby={`${id}-update-title`}>
      <div className="settings-update-head">
        <h3 id={`${id}-update-title`}>版本与更新</h3>
        <button type="button" disabled={checkingUpdate} onClick={() => void runUpdateCheck()}>
          {checkingUpdate
            ? <LoaderCircle size={15} aria-hidden="true" className="spin" />
            : <RefreshCw size={15} aria-hidden="true" />}
          {checkingUpdate ? '正在检查…' : '检查更新'}
        </button>
      </div>
      <p className="muted">
        {currentUpdate
          ? `当前版本 v${currentUpdate.currentVersion} · ${currentUpdate.message ?? (currentUpdate.hasUpdate ? `发现新版本 v${currentUpdate.latestVersion}` : '当前已是最新版本')}`
          : '点击「检查更新」查看是否有新版本可用。'}
      </p>
      {updateError && <p className="settings-probe settings-probe-error" role="alert">{updateError}</p>}
      {currentUpdate?.hasUpdate && (
        <div className="settings-desktop-links">
          {deployMode === 'desktop' && safeReleaseUrl(currentUpdate.installerUrl) && (
            <a href={safeReleaseUrl(currentUpdate.installerUrl)!} target="_blank" rel="noreferrer">
              下载安装包 v{currentUpdate.latestVersion}
            </a>
          )}
          {deployMode === 'desktop' && safeReleaseUrl(currentUpdate.portableUrl) && (
            <a href={safeReleaseUrl(currentUpdate.portableUrl)!} target="_blank" rel="noreferrer">
              下载便携版
            </a>
          )}
          {safeReleaseUrl(currentUpdate.releaseUrl) && (
            <a href={safeReleaseUrl(currentUpdate.releaseUrl)!} target="_blank" rel="noreferrer">
              查看更新日志
            </a>
          )}
        </div>
      )}
    </section>
  </dialog>;
}
