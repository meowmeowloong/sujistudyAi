import { useEffect, useId, useLayoutEffect, useRef, useState } from 'react';
import type { KeyboardEvent } from 'react';
import { Settings2, X } from 'lucide-react';
import { deleteModelSlotConfig, getLlmConfig, saveModelSlotConfig, testModelSlotConfig } from '../api';
import type { ModelCapability, ModelConnectivityResult, ModelSlotPayload } from '../api';
import { errorMessage } from '../lib/formatters';
import { emptyModelSlot, modelCapabilities, readUserModelSlots } from '../lib/models';
import type { NormalizedModelSlots } from '../lib/models';

type Action = 'test' | 'save' | 'delete';
type Feedback = { kind: 'success' | 'error'; message: string } | { kind: 'probe'; result: ModelConnectivityResult };

export default function ModelSettings({ open = true, initialSlot = 'chat', quotaLimit, quotaUnlimited, onDismiss, onConfigChanged }: {
  open?: boolean;
  initialSlot?: ModelCapability;
  quotaLimit: number;
  quotaUnlimited?: boolean;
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
  const [draft, setDraft] = useState<Partial<ModelSlotPayload>>({});
  const [pending, setPending] = useState<{ action: Action; slot: ModelCapability } | null>(null);
  const [feedback, setFeedback] = useState<Feedback | null>(null);
  const slot = slots?.[active];
  const busy = pending !== null;
  const activeAction = pending?.slot === active ? pending.action : null;
  const fields: ModelSlotPayload = {
    baseUrl: draft.baseUrl ?? slot?.baseUrl ?? '',
    model: draft.model ?? slot?.model ?? '',
    apiKey: draft.apiKey ?? '',
  };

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
    setSlots(null);
    void getLlmConfig(controller.signal).then((result) => {
      if (!controller.signal.aborted) setSlots(readUserModelSlots(result));
    }).catch((cause: unknown) => {
      if (!controller.signal.aborted) setFeedback({ kind: 'error', message: errorMessage(cause) });
    });
    return () => controller.abort();
  }, [open, initialSlot]);

  function dismiss() {
    selectionVersion.current += 1;
    setActive(initialSlot);
    setDraft({});
    setFeedback(null);
    closeDialog.current?.();
    onDismiss();
  }

  function select(next: ModelCapability) {
    if (next === active) return;
    selectionVersion.current += 1;
    setActive(next);
    setDraft({});
    setFeedback(null);
  }

  function onTabKeyDown(event: KeyboardEvent<HTMLDivElement>) {
    const count = modelCapabilities.length;
    const index = modelCapabilities.findIndex(({ slot: capability }) => capability === active);
    let next: number;
    switch (event.key) {
      case 'ArrowLeft': next = (index + count - 1) % count; break;
      case 'ArrowRight': next = (index + 1) % count; break;
      case 'Home': next = 0; break;
      case 'End': next = count - 1; break;
      default: return;
    }
    event.preventDefault();
    select(modelCapabilities[next].slot);
    event.currentTarget.querySelectorAll('button')[next]?.focus();
  }

  function edit(field: keyof ModelSlotPayload, value: string) {
    setDraft((current) => ({ ...current, [field]: value }));
    setFeedback(null);
  }

  async function run(action: Action) {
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
    {!slots && !feedback && <p role="status">正在加载模型设置…</p>}
    {slots && <>
      <div className="settings-tabs" role="tablist" aria-label="模型能力" onKeyDown={onTabKeyDown}>
        {modelCapabilities.map(({ slot: capability, title, description }) => {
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
      {modelCapabilities.map(({ slot: capability }) => <div key={capability} role="tabpanel" id={`${id}-${capability}-panel`}
        aria-labelledby={`${id}-${capability}-tab`} hidden={capability !== active}>
        {capability === active && slot && <form className="account-form settings-form" method="post" autoComplete="off"
          onSubmit={(event) => { event.preventDefault(); void run('save'); }}>
          <label htmlFor={`${formId}-base-url`}>模型地址</label>
          <input id={`${formId}-base-url`} name="baseUrl" type="url" value={fields.baseUrl} required readOnly={busy}
            onChange={(event) => edit('baseUrl', event.target.value)} />
          <label htmlFor={`${formId}-model`}>模型名称</label>
          <input id={`${formId}-model`} name="model" value={fields.model} required readOnly={busy}
            onChange={(event) => edit('model', event.target.value)} />
          <label htmlFor={`${formId}-api-key`}>API Key</label>
          <input id={`${formId}-api-key`} name="apiKey" type="password" autoComplete="off" value={fields.apiKey}
            placeholder={slot.keyMask ?? undefined} aria-describedby={slot.configured ? `${formId}-key-help` : undefined}
            required={!slot.configured} readOnly={busy} onChange={(event) => edit('apiKey', event.target.value)} />
          {slot.configured && <p className="muted" id={`${formId}-key-help`}>留空可保留已保存的 API Key。</p>}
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
  </dialog>;
}
