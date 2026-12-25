import { useEffect, useId, useRef, useState } from 'react';
import type { FormEvent } from 'react';
import { GlassSelect } from './GlassSelect';
import {
  CheckCircle2, CircleAlert, Cloud, Laptop, Link, LoaderCircle, RefreshCw, ShieldCheck, Sparkles,
} from 'lucide-react';
import {
  ApiError, applyDesktopPresetKey, claimDesktopTrial, completeDesktopOnboarding, ensureDesktopSession,
  getDesktopFfmpegStatus, getDesktopStatus, initializeSystem, installDesktopFfmpeg, setToken,
} from '../api';
import type {
  DesktopStatus,
  DesktopTrialClaimResponse,
  FfmpegStatus,
  ModelCapability,
  ModelSlotPayload,
  SetupInitializePayload,
  SetupInitializeResponse,
  SetupStatus,
} from '../api';
import { errorMessage } from '../lib/formatters';
import { modelCapabilities, modelProviderPresets } from '../lib/models';
import ThemeToggle from './ThemeToggle';
import { Brand } from './Ui';

type Step = 1 | 2 | 3;
type DeployMode = 'local' | 'cloud';
type RegistrationMode = 'off' | 'open' | 'jlu-email';
type SetupCompletionResult = SetupInitializeResponse | DesktopStatus;

interface SetupWizardProps {
  initialStatus?: SetupStatus | null;
  onCompleted: (result: SetupCompletionResult) => void;
  onAlreadyInitialized?: () => void;
}

type ModelDrafts = Record<ModelCapability, ModelSlotPayload>;

const emptyDrafts: ModelDrafts = {
  chat: { baseUrl: '', model: '', apiKey: '' },
  asr: { baseUrl: '', model: '', apiKey: '' },
  ocr: { baseUrl: '', model: '', apiKey: '' },
  embedding: { baseUrl: '', model: '', apiKey: '' },
};

const emailPattern = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

function parseDomainsText(text: string): string[] {
  return Array.from(new Set(
    text
      .split(',')
      .map((item) => item.trim().toLowerCase())
      .filter(Boolean),
  ));
}

function hasAnyValue(slot: ModelSlotPayload): boolean {
  return Boolean(slot.baseUrl.trim() || slot.model.trim() || slot.apiKey.trim());
}

function hasCompleteValue(slot: ModelSlotPayload): boolean {
  return Boolean(slot.baseUrl.trim() && slot.model.trim() && slot.apiKey.trim());
}

function ClassicSetupWizard({
  initialStatus,
  onCompleted,
  onAlreadyInitialized,
}: SetupWizardProps) {
  const id = useId();
  const [step, setStep] = useState<Step>(1);
  const [deployMode, setDeployMode] = useState<DeployMode>(
    initialStatus?.deployMode === 'cloud' ? 'cloud' : 'local',
  );
  const [adminUsername, setAdminUsername] = useState('');
  const [adminEmail, setAdminEmail] = useState('');
  const [adminPassword, setAdminPassword] = useState('');
  const [confirmPassword, setConfirmPassword] = useState('');
  const [registrationMode, setRegistrationMode] = useState<RegistrationMode>(
    initialStatus?.registrationMode ?? 'jlu-email',
  );
  const [allowedDomainsText, setAllowedDomainsText] = useState(
    initialStatus?.allowedEmailDomains?.length ? initialStatus.allowedEmailDomains.join(', ') : '',
  );
  const [defaultDailyQuota, setDefaultDailyQuota] = useState(
    String(initialStatus?.defaultDailyQuota ?? 20),
  );
  const [emailVerifyEnabled, setEmailVerifyEnabled] = useState(initialStatus?.emailVerifyEnabled ?? false);
  const [models, setModels] = useState<ModelDrafts>(emptyDrafts);
  const [activeSlot, setActiveSlot] = useState<ModelCapability>('chat');
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState('');
  const [conflict, setConflict] = useState(false);

  function selectDeployMode(mode: DeployMode) {
    setDeployMode(mode);
    setError('');
    if (mode === 'cloud' && registrationMode === 'off') {
      setRegistrationMode('jlu-email');
    }
  }

  function editModel(slot: ModelCapability, field: keyof ModelSlotPayload, value: string) {
    setModels((current) => ({
      ...current,
      [slot]: { ...current[slot], [field]: value },
    }));
    setError('');
  }

  function validateAccountStep(): string | null {
    const username = adminUsername.trim();
    const email = adminEmail.trim();
    if (!username || Array.from(username).length > 64) {
      return '管理员用户名必须为 1 到 64 个字符。';
    }
    if (deployMode === 'cloud') {
      if (!email || !emailPattern.test(email)) {
        return '云端多用户版必须填写有效的管理员邮箱。';
      }
    } else if (email && !emailPattern.test(email)) {
      return '管理员邮箱格式无效。';
    }
    if (!adminPassword.trim() || Array.from(adminPassword).length < 8) {
      return '管理员密码至少需要 8 位。';
    }
    if (adminPassword !== confirmPassword) {
      return '两次输入的密码不一致。';
    }
    return null;
  }

  function collectModels(skipModels: boolean): {
    payload?: Partial<Record<ModelCapability, ModelSlotPayload>>;
    validationError?: string;
  } {
    if (skipModels) return {};
    const collected: Partial<Record<ModelCapability, ModelSlotPayload>> = {};
    for (const { slot, title } of modelCapabilities) {
      const draft = models[slot];
      if (!hasAnyValue(draft)) continue;
      if (!hasCompleteValue(draft)) {
        return {
          validationError: `「${title}」模型请填写完整的模型地址、模型名称和 API Key，或全部留空跳过。`,
        };
      }
      collected[slot] = {
        baseUrl: draft.baseUrl.trim(),
        model: draft.model.trim(),
        apiKey: draft.apiKey.trim(),
      };
    }
    return Object.keys(collected).length > 0 ? { payload: collected } : {};
  }

  function goNext() {
    if (submitting) return;
    setError('');
    if (step === 1) {
      setStep(2);
      return;
    }
    if (step === 2) {
      const accountError = validateAccountStep();
      if (accountError) {
        setError(accountError);
        return;
      }
      setStep(3);
    }
  }

  function goBack() {
    if (submitting || step === 1) return;
    setError('');
    setStep((current) => (current === 3 ? 2 : 1));
  }

  async function submitSetup(skipModels = false) {
    if (submitting) return;
    const accountError = validateAccountStep();
    if (accountError) {
      setError(accountError);
      setStep(2);
      return;
    }

    let quotaNumber = 20;
    if (deployMode === 'cloud') {
      const trimmedQuota = defaultDailyQuota.trim();
      quotaNumber = trimmedQuota ? Number(trimmedQuota) : 20;
      if (!Number.isInteger(quotaNumber) || quotaNumber < 0) {
        setError('默认每日免费额度必须为大于或等于 0 的整数。');
        return;
      }
    }

    const { payload: modelPayload, validationError } = collectModels(skipModels);
    if (validationError) {
      setError(validationError);
      return;
    }

    const body: SetupInitializePayload = {
      deployMode,
      adminUsername: adminUsername.trim(),
      adminEmail: adminEmail.trim() || undefined,
      adminPassword,
      ...(deployMode === 'cloud'
        ? {
            registrationMode,
            allowedEmailDomains: parseDomainsText(allowedDomainsText),
            defaultDailyQuota: quotaNumber,
            emailVerifyEnabled,
          }
        : {}),
      ...(modelPayload ? { models: modelPayload } : {}),
    };

    setSubmitting(true);
    setError('');
    setConflict(false);
    try {
      const result = await initializeSystem(body);
      onCompleted(result);
    } catch (cause) {
      if (cause instanceof ApiError && cause.status === 409) {
        setConflict(true);
      }
      setError(errorMessage(cause));
    } finally {
      setSubmitting(false);
    }
  }

  function handleFormSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (step < 3) {
      goNext();
      return;
    }
    void submitSetup(false);
  }

  const slotInfo = modelCapabilities.find(({ slot }) => slot === activeSlot)!;
  const activeDraft = models[activeSlot];

  const modelSlotPanel = (
    <div className="setup-models">
      <div className="settings-tabs" role="tablist" aria-label="初始化默认模型">
        {modelCapabilities.map(({ slot, title, description }) => {
          const filled = hasCompleteValue(models[slot]);
          const partial = !filled && hasAnyValue(models[slot]);
          return (
            <button
              key={slot}
              type="button"
              className="settings-tab"
              role="tab"
              aria-selected={slot === activeSlot}
              disabled={submitting}
              onClick={() => setActiveSlot(slot)}
            >
              <span>{title}</span>
              <span className="settings-tab-description">{description}</span>
              <span className={`badge settings-slot-badge${filled ? ' badge-done' : partial ? ' badge-pending' : ''}`}>
                {filled ? '已填写' : partial ? '待补全' : '可跳过'}
              </span>
            </button>
          );
        })}
      </div>
      <div className="account-form setup-model-fields" role="tabpanel" aria-label={slotInfo.title}>
        <label htmlFor={`${id}-${activeSlot}-base-url`}>{slotInfo.title} · 模型地址</label>
        <input
          id={`${id}-${activeSlot}-base-url`}
          type="url"
          placeholder="https://api.example.com/v1"
          value={activeDraft.baseUrl}
          disabled={submitting}
          onChange={(event) => editModel(activeSlot, 'baseUrl', event.target.value)}
        />
        <label htmlFor={`${id}-${activeSlot}-model`}>{slotInfo.title} · 模型名称</label>
        <input
          id={`${id}-${activeSlot}-model`}
          placeholder="例如 gpt-4o-mini 或 qwen-plus"
          value={activeDraft.model}
          disabled={submitting}
          onChange={(event) => editModel(activeSlot, 'model', event.target.value)}
        />
        <label htmlFor={`${id}-${activeSlot}-api-key`}>{slotInfo.title} · API Key</label>
        <input
          id={`${id}-${activeSlot}-api-key`}
          type="password"
          autoComplete="off"
          placeholder="留空可稍后在设置中补充"
          value={activeDraft.apiKey}
          disabled={submitting}
          onChange={(event) => editModel(activeSlot, 'apiKey', event.target.value)}
        />
      </div>
    </div>
  );

  return (
    <main className="setup-wizard">
      <header className="sign-in-header">
        <Brand />
        <ThemeToggle />
      </header>

      <section className="panel setup-card" aria-labelledby={`${id}-title`}>
        <div className="setup-intro">
          <div className="setup-badge-row">
            <span className="badge badge-active"><Sparkles size={13} aria-hidden="true" />首次初始化</span>
          </div>
          <h1 id={`${id}-title`}>欢迎使用速吉学习</h1>
          <p className="muted">无需预置任何密钥，三步完成部署形态、管理员账号与初始模型设置。</p>
        </div>

        <ol className="setup-steps" aria-label="初始化步骤">
          {[
            { num: 1 as Step, label: '选择部署形态' },
            { num: 2 as Step, label: '创建管理员' },
            { num: 3 as Step, label: deployMode === 'local' ? '模型配置（可选）' : '云端策略与模型' },
          ].map((item) => (
            <li
              key={item.num}
              className={`setup-step${step === item.num ? ' is-current' : step > item.num ? ' is-done' : ''}`}
              aria-current={step === item.num ? 'step' : undefined}
            >
              <span className="setup-step-num">{item.num}</span>
              <span>{item.label}</span>
            </li>
          ))}
        </ol>

        <form className="setup-form" onSubmit={handleFormSubmit} noValidate>
          {step === 1 && (
            <fieldset className="setup-fieldset">
              <legend>选择最适合当前运行环境的部署形态</legend>
              <div className="setup-mode-grid">
                <label className={`setup-mode-card${deployMode === 'local' ? ' is-selected' : ''}`}>
                  <input
                    type="radio"
                    name="deployMode"
                    value="local"
                    checked={deployMode === 'local'}
                    disabled={submitting}
                    onChange={() => selectDeployMode('local')}
                  />
                  <div className="setup-mode-head">
                    <Laptop size={20} aria-hidden="true" />
                    <strong>本地个人版</strong>
                  </div>
                  <p className="muted">单机自用、不限每日次数、开放本地录播导入。</p>
                </label>

                <label className={`setup-mode-card${deployMode === 'cloud' ? ' is-selected' : ''}`}>
                  <input
                    type="radio"
                    name="deployMode"
                    value="cloud"
                    checked={deployMode === 'cloud'}
                    disabled={submitting}
                    onChange={() => selectDeployMode('cloud')}
                  />
                  <div className="setup-mode-head">
                    <Cloud size={20} aria-hidden="true" />
                    <strong>云端多用户版</strong>
                  </div>
                  <p className="muted">支持高校邮箱／开放注册、每日额度管理与管理员后台。</p>
                </label>
              </div>
            </fieldset>
          )}

          {step === 2 && (
            <div className="account-form">
              <div className="setup-step-note">
                <ShieldCheck size={17} aria-hidden="true" />
                <span>
                  {deployMode === 'cloud'
                    ? '云端多用户版管理员将拥有用户管理、额度调整与默认模型配置权限。'
                    : '本地个人版管理员可直接登录工作区并随时调整模型设置。'}
                </span>
              </div>
              <label htmlFor={`${id}-admin-username`}>管理员用户名</label>
              <input
                id={`${id}-admin-username`}
                name="adminUsername"
                type="text"
                placeholder="例如 admin"
                value={adminUsername}
                autoComplete="username"
                disabled={submitting}
                required
                onChange={(event) => {
                  setAdminUsername(event.target.value);
                  setError('');
                }}
              />

              <label htmlFor={`${id}-admin-email`}>
                {deployMode === 'cloud' ? '管理员邮箱（必填）' : '管理员邮箱（选填）'}
              </label>
              <input
                id={`${id}-admin-email`}
                name="adminEmail"
                type="email"
                placeholder={deployMode === 'cloud' ? 'admin@jlu.edu.cn' : '选填，例如 name@example.com'}
                value={adminEmail}
                autoComplete="email"
                disabled={submitting}
                required={deployMode === 'cloud'}
                onChange={(event) => {
                  setAdminEmail(event.target.value);
                  setError('');
                }}
              />

              <label htmlFor={`${id}-admin-password`}>管理员密码（至少 8 位）</label>
              <input
                id={`${id}-admin-password`}
                name="adminPassword"
                type="password"
                value={adminPassword}
                autoComplete="new-password"
                disabled={submitting}
                required
                onChange={(event) => {
                  setAdminPassword(event.target.value);
                  setError('');
                }}
              />

              <label htmlFor={`${id}-confirm-password`}>确认管理员密码</label>
              <input
                id={`${id}-confirm-password`}
                name="confirmPassword"
                type="password"
                value={confirmPassword}
                autoComplete="new-password"
                disabled={submitting}
                required
                onChange={(event) => {
                  setConfirmPassword(event.target.value);
                  setError('');
                }}
              />
            </div>
          )}

          {step === 3 && deployMode === 'local' && (
            <div className="setup-step-content">
              <p className="muted">
                可在此填写「文本对话 / 语音转写 / 视觉识别 / 向量嵌入」默认模型；也可以全部留空，直接进入工作区后再到「模型设置」中配置。
              </p>
              {modelSlotPanel}
            </div>
          )}

          {step === 3 && deployMode === 'cloud' && (
            <div className="setup-step-content">
              <div className="account-form">
                <label htmlFor={`${id}-reg-mode`}>注册策略</label>
                <GlassSelect
                  id={`${id}-reg-mode`}
                  name="registrationMode"
                  aria-label="注册策略"
                  value={registrationMode}
                  disabled={submitting}
                  options={[
                    { value: 'jlu-email', label: '邮箱注册（邮件验证码）' },
                    { value: 'open', label: '开放注册（用户名注册）' },
                    { value: 'off', label: '关闭注册（仅管理员新建用户）' },
                  ]}
                  onChange={(value) => {
                    setRegistrationMode(value as RegistrationMode);
                    setError('');
                  }}
                />

                <label htmlFor={`${id}-domains`}>允许邮箱域名（英文逗号分隔）</label>
                <input
                  id={`${id}-domains`}
                  name="allowedEmailDomains"
                  type="text"
                  value={allowedDomainsText}
                  placeholder="jlu.edu.cn"
                  disabled={submitting}
                  onChange={(event) => {
                    setAllowedDomainsText(event.target.value);
                    setError('');
                  }}
                />
                <p className="muted">管理员邮箱所属域名会自动加入白名单。</p>

                <label className="account-checkbox">
                  <input type="checkbox" name="emailVerifyEnabled" checked={emailVerifyEnabled} disabled={submitting}
                    onChange={(event) => setEmailVerifyEnabled(event.target.checked)} />
                  启用注册邮箱验证码
                </label>

                <label htmlFor={`${id}-daily-quota`}>默认每日免费额度</label>
                <input
                  id={`${id}-daily-quota`}
                  name="defaultDailyQuota"
                  type="number"
                  min={0}
                  step={1}
                  value={defaultDailyQuota}
                  disabled={submitting}
                  onChange={(event) => {
                    setDefaultDailyQuota(event.target.value);
                    setError('');
                  }}
                />
                <p className="muted">每位用户每天可免费使用的生成与追问次数，自备对话模型 Key 的用户不扣减。</p>
              </div>

              <details className="setup-optional-models">
                <summary>可选：配置平台共享默认模型（四槽位，可稍后在管理后台修改）</summary>
                {modelSlotPanel}
              </details>
            </div>
          )}

          {error && (
            <div className="setup-error-box" role="alert">
              <p className="error">{error}</p>
              {conflict && onAlreadyInitialized && (
                <button type="button" onClick={onAlreadyInitialized}>前往登录</button>
              )}
            </div>
          )}

          <div className="setup-actions">
            {step > 1 && (
              <button type="button" disabled={submitting} onClick={goBack}>
                上一步
              </button>
            )}
            <div className="setup-actions-right">
              {step < 3 ? (
                <button type="submit" className="primary" disabled={submitting}>
                  下一步
                </button>
              ) : (
                <>
                  {deployMode === 'local' && (
                    <button type="button" disabled={submitting} onClick={() => void submitSetup(true)}>
                      {submitting ? '正在初始化…' : '跳过并完成初始化'}
                    </button>
                  )}
                  <button type="submit" className="primary" disabled={submitting}>
                    {submitting ? '正在初始化…' : '完成初始化'}
                  </button>
                </>
              )}
            </div>
          </div>
        </form>
      </section>
    </main>
  );
}

type DesktopStep = 1 | 2 | 3;
type DesktopModelSource = 'trial' | 'personal';

const desktopProviders = modelProviderPresets.filter((preset) =>
  ['siliconflow', 'bigmodel', 'bailian'].includes(preset.id));

function DesktopSetupWizard({ onCompleted }: SetupWizardProps) {
  const id = useId();
  const [step, setStep] = useState<DesktopStep>(1);
  const [desktopStatus, setDesktopStatus] = useState<DesktopStatus | null>(null);
  const [statusError, setStatusError] = useState('');
  const [starting, setStarting] = useState(false);
  const [startError, setStartError] = useState('');
  const [source, setSource] = useState<DesktopModelSource>('trial');
  const [claiming, setClaiming] = useState(false);
  const [claimError, setClaimError] = useState('');
  const [claimResult, setClaimResult] = useState<DesktopTrialClaimResponse | null>(null);
  const [providerId, setProviderId] = useState(desktopProviders[0]?.id ?? 'siliconflow');
  const [apiKey, setApiKey] = useState('');
  const [applying, setApplying] = useState(false);
  const [applyError, setApplyError] = useState('');
  const [applySuccess, setApplySuccess] = useState('');
  const [ffmpegStatus, setFfmpegStatus] = useState<FfmpegStatus | null>(null);
  const [ffmpegLoading, setFfmpegLoading] = useState(false);
  const [ffmpegError, setFfmpegError] = useState('');
  const [ffmpegMessage, setFfmpegMessage] = useState('');
  const [installing, setInstalling] = useState(false);
  const [completing, setCompleting] = useState(false);
  const [completeError, setCompleteError] = useState('');
  const fallbackFfmpeg = useRef<FfmpegStatus | null>(null);
  fallbackFfmpeg.current = desktopStatus?.ffmpeg ?? null;

  useEffect(() => {
    const controller = new AbortController();
    void getDesktopStatus(controller.signal).then((result) => {
      if (controller.signal.aborted) return;
      setDesktopStatus(result);
      setStatusError('');
    }).catch((cause: unknown) => {
      if (controller.signal.aborted) return;
      setStatusError(errorMessage(cause) || '读取桌面端本机状态失败。');
    });
    return () => controller.abort();
  }, []);

  useEffect(() => {
    if (step !== 3) return;
    const controller = new AbortController();
    setFfmpegLoading(true);
    setFfmpegError('');
    if (fallbackFfmpeg.current) setFfmpegStatus((previous) => previous ?? fallbackFfmpeg.current);
    void getDesktopFfmpegStatus(controller.signal).then((result) => {
      if (controller.signal.aborted) return;
      if (result) setFfmpegStatus(result);
    }).catch((cause: unknown) => {
      if (controller.signal.aborted) return;
      if (!fallbackFfmpeg.current) {
        setFfmpegError(errorMessage(cause) || '读取 FFmpeg 体检状态失败，请重试。');
      }
    }).finally(() => {
      if (!controller.signal.aborted) setFfmpegLoading(false);
    });
    return () => controller.abort();
  }, [step]);

  async function startDesktopSetup() {
    if (starting) return;
    setStarting(true);
    setStartError('');
    try {
      const result = await ensureDesktopSession();
      setToken(result.token, result.previewToken);
      setStep(2);
    } catch (cause) {
      setStartError(errorMessage(cause) || '建立本机会话失败，请重试。');
    } finally {
      setStarting(false);
    }
  }

  async function handleClaimTrial() {
    if (claiming) return;
    setClaiming(true);
    setClaimError('');
    try {
      const result = await claimDesktopTrial();
      setClaimResult(result);
      if (result?.status) {
        setDesktopStatus(result.status);
      } else if (result) {
        setDesktopStatus((previous) => previous ? {
          ...previous,
          usingTrialGateway: result.usingTrialGateway,
          modelsConfigured: result.modelsConfigured,
          trialRemainingUnits: result.remainingUnits,
          trialLimitUnits: result.limitUnits,
          onboardingCompleted: result.onboardingCompleted,
        } : previous);
      }
    } catch (cause) {
      setClaimError(errorMessage(cause) || '免费体验领取失败，可切换到「使用我的 API Key」填写个人 Key。');
    } finally {
      setClaiming(false);
    }
  }

  async function handleApplyKey() {
    if (applying) return;
    const key = apiKey.trim();
    if (!key) {
      setApplyError('请先粘贴你的 API Key。');
      setApplySuccess('');
      return;
    }
    const preset = desktopProviders.find((item) => item.id === providerId) ?? desktopProviders[0];
    if (!preset) return;
    setApplying(true);
    setApplyError('');
    setApplySuccess('');
    try {
      const status = await applyDesktopPresetKey({
        baseUrl: preset.baseUrl,
        apiKey: key,
        models: preset.models,
      });
      if (status) setDesktopStatus(status);
      setApplySuccess(`已将 ${preset.name} 应用到全部可用模型槽位。`);
    } catch (cause) {
      setApplyError(errorMessage(cause) || '应用 API Key 失败，请检查 Key 是否正确后重试。');
    } finally {
      setApplying(false);
    }
  }

  async function refreshFfmpeg() {
    if (ffmpegLoading || installing) return;
    setFfmpegLoading(true);
    setFfmpegError('');
    try {
      const result = await getDesktopFfmpegStatus();
      if (result) setFfmpegStatus(result);
    } catch (cause) {
      setFfmpegError(errorMessage(cause) || '重新检测 FFmpeg 失败，请稍后再试。');
    } finally {
      setFfmpegLoading(false);
    }
  }

  async function handleInstallFfmpeg() {
    if (installing) return;
    setInstalling(true);
    setFfmpegError('');
    setFfmpegMessage('');
    try {
      const result = await installDesktopFfmpeg();
      if (result) setFfmpegStatus(result);
      setFfmpegMessage(result?.available ? 'FFmpeg 安装完成，已就绪。' : 'FFmpeg 安装请求已完成，请查看体检状态。');
    } catch (cause) {
      setFfmpegError(errorMessage(cause) || 'FFmpeg 安装失败，请检查网络或手动安装后重新检测。');
    } finally {
      setInstalling(false);
    }
  }

  async function handleComplete() {
    if (completing) return;
    setCompleting(true);
    setCompleteError('');
    try {
      const status = await completeDesktopOnboarding();
      onCompleted(status);
    } catch (cause) {
      setCompleteError(errorMessage(cause) || '完成桌面引导失败，请重试。');
    } finally {
      setCompleting(false);
    }
  }

  const selectedProvider = desktopProviders.find((preset) => preset.id === providerId) ?? desktopProviders[0];
  const currentFfmpeg = ffmpegStatus ?? desktopStatus?.ffmpeg ?? null;
  const ffmpegReady = Boolean(currentFfmpeg?.available);
  const ffprobeReady = Boolean(currentFfmpeg?.ffprobe?.available);
  const ffmpegInstalling = installing || Boolean(currentFfmpeg?.installing);
  const modelsReady = Boolean(desktopStatus?.modelsConfigured || claimResult?.modelsConfigured || applySuccess);
  const trialRemaining = claimResult?.remainingUnits ?? desktopStatus?.trialRemainingUnits ?? 0;
  const trialLimit = claimResult?.limitUnits ?? desktopStatus?.trialLimitUnits ?? 0;
  const trialActive = Boolean(claimResult || desktopStatus?.usingTrialGateway);
  const step2Busy = claiming || applying;

  return (
    <main className="setup-wizard">
      <header className="sign-in-header">
        <Brand />
        <ThemeToggle />
      </header>

      <section className="panel setup-card desktop-setup-card" aria-labelledby={`${id}-title`}>
        <div className="setup-intro">
          <div className="setup-badge-row">
            <span className="badge badge-active"><Sparkles size={13} aria-hidden="true" />桌面端启程向导</span>
          </div>
          <h1 id={`${id}-title`}>欢迎使用速吉学习桌面端</h1>
          <p className="muted">
            免登录单机使用，数据全部留在您的电脑上。三步完成模型来源与本机依赖配置。
          </p>
        </div>

        <ol className="setup-steps" aria-label="桌面端启程步骤">
          {([
            { num: 1 as DesktopStep, label: '本机工作区就绪' },
            { num: 2 as DesktopStep, label: '选择模型来源' },
            { num: 3 as DesktopStep, label: '本机依赖体检与完成' },
          ]).map((item) => (
            <li
              key={item.num}
              className={`setup-step${step === item.num ? ' is-current' : step > item.num ? ' is-done' : ''}`}
              aria-current={step === item.num ? 'step' : undefined}
            >
              <span className="setup-step-num">{item.num}</span>
              <span>{item.label}</span>
            </li>
          ))}
        </ol>

        {step === 1 && (
          <section className="setup-step-content desktop-setup-step" aria-label="本机工作区就绪">
            <div className="setup-step-note">
              <Laptop size={17} aria-hidden="true" />
              <span>免登录单机使用，数据全部留在您的电脑上</span>
            </div>
            <div className="desktop-data-dir glass">
              <span className="muted">本机数据目录</span>
              <code>
                {desktopStatus?.dataDir
                  || (statusError ? '启动后自动生成于本机用户目录' : '正在读取本机数据目录…')}
              </code>
            </div>
            <p className="muted">点击「开始配置」将静默建立本机账户会话，无需注册、无需输入密码。</p>
            {statusError && <p className="error" role="alert">{statusError}</p>}
            {startError && <p className="error" role="alert">{startError}</p>}
          </section>
        )}

        {step === 2 && (
          <section className="setup-step-content desktop-setup-step" aria-label="选择模型来源">
            <div className="desktop-source-switch" role="group" aria-label="选择模型来源">
              <button
                type="button"
                className="desktop-source-pill"
                aria-pressed={source === 'trial'}
                disabled={step2Busy}
                onClick={() => { setSource('trial'); setClaimError(''); }}
              >
                免配置免费体验
              </button>
              <button
                type="button"
                className="desktop-source-pill"
                aria-pressed={source === 'personal'}
                disabled={step2Busy}
                onClick={() => { setSource('personal'); setApplyError(''); }}
              >
                使用我的 API Key（推荐大视频/长期使用）
              </button>
            </div>

            {source === 'trial' && (
              <div className="desktop-setup-panel glass">
                <h2><Sparkles size={17} aria-hidden="true" />免配置免费体验</h2>
                <p className="muted">通过本机机器码免密领取小额体验额度，无需注册，也不用填写 API Key。</p>
                {desktopStatus?.machineCodeHash && (
                  <p className="muted">本机机器码：<code>{desktopStatus.machineCodeHash.slice(0, 12)}…</code></p>
                )}
                {desktopStatus && !desktopStatus.trialGatewayConfigured && (
                  <p className="desktop-setup-warning glass" role="note">
                    <CircleAlert size={16} aria-hidden="true" />
                    公益体验网关暂不可用，请切换到「使用我的 API Key」填写硅基流动或智谱个人 Key。
                  </p>
                )}
                <div className="desktop-setup-inline-actions">
                  <button type="button" className="primary" disabled={claiming} onClick={() => void handleClaimTrial()}>
                    {claiming ? <LoaderCircle size={16} aria-hidden="true" className="spin" /> : <Sparkles size={16} aria-hidden="true" />}
                    {claiming ? '正在领取体验额度…' : '一键领取并配置体验额度'}
                  </button>
                </div>
                {claimError && (
                  <p className="desktop-setup-warning glass" role="alert">
                    <CircleAlert size={16} aria-hidden="true" />
                    {claimError} 可切换到「使用我的 API Key」填写个人 Key。
                  </p>
                )}
                {trialActive && (
                  <p className="desktop-setup-success glass" role="status">
                    <CheckCircle2 size={16} aria-hidden="true" />
                    免费体验额度已领取：剩余 {trialRemaining} ／ 总计 {trialLimit}；4 个模型槽位已就绪（文本对话、语音转写、视觉识别、向量嵌入）。
                  </p>
                )}
                <p className="muted">若想使用大视频或长期使用，可在上方切换到「使用我的 API Key」填写个人 Key。</p>
              </div>
            )}

            {source === 'personal' && selectedProvider && (
              <div className="desktop-setup-panel glass">
                <h2><ShieldCheck size={17} aria-hidden="true" />使用我的 API Key（推荐大视频/长期使用）</h2>
                <p className="muted">选择平台预设并粘贴 1 个 API Key，将自动填充对应的全部可用模型槽位。</p>
                <div className="desktop-provider-pills" role="group" aria-label="平台预设">
                  {desktopProviders.map((preset) => (
                    <button
                      key={preset.id}
                      type="button"
                      className="desktop-provider-pill"
                      aria-pressed={preset.id === providerId}
                      disabled={applying}
                      onClick={() => {
                        setProviderId(preset.id);
                        setApplyError('');
                        setApplySuccess('');
                      }}
                    >
                      {preset.name}
                    </button>
                  ))}
                </div>
                <p className="muted">
                  {selectedProvider.freeTierHint}
                  {selectedProvider.keyUrl && <>
                    {' '}
                    <a href={selectedProvider.keyUrl} target="_blank" rel="noreferrer">
                      <Link size={14} aria-hidden="true" style={{ verticalAlign: '-2px' }} />前往官网获取免费 Key
                    </a>
                  </>}
                </p>
                <label htmlFor={`${id}-desktop-api-key`}>API Key</label>
                <input
                  id={`${id}-desktop-api-key`}
                  name="desktopApiKey"
                  type="password"
                  autoComplete="off"
                  value={apiKey}
                  disabled={applying}
                  placeholder="粘贴你的 API Key"
                  onChange={(event) => {
                    setApiKey(event.target.value);
                    setApplyError('');
                    setApplySuccess('');
                  }}
                />
                <div className="desktop-setup-inline-actions">
                  <button type="button" className="primary" disabled={applying} onClick={() => void handleApplyKey()}>
                    {applying ? <LoaderCircle size={16} aria-hidden="true" className="spin" /> : <ShieldCheck size={16} aria-hidden="true" />}
                    {applying ? '正在应用…' : '一键应用全部可用槽位'}
                  </button>
                </div>
                {applyError && (
                  <p className="desktop-setup-warning glass" role="alert">
                    <CircleAlert size={16} aria-hidden="true" />
                    {applyError}
                  </p>
                )}
                {applySuccess && (
                  <p className="desktop-setup-success glass" role="status">
                    <CheckCircle2 size={16} aria-hidden="true" />
                    {applySuccess}
                  </p>
                )}
              </div>
            )}
          </section>
        )}

        {step === 3 && (
          <section className="setup-step-content desktop-setup-step" aria-label="本机依赖体检与完成">
            <div className="desktop-setup-panel glass">
              <h2><ShieldCheck size={17} aria-hidden="true" />FFmpeg / ffprobe 体检与模型配置</h2>
              <div className="desktop-dependency-list">
                <div className="desktop-dependency-row">
                  <div className="desktop-dependency-heading">
                    <strong>FFmpeg</strong>
                    <span className={`badge ${ffmpegReady ? 'badge-done' : 'badge-pending'}`}>
                      {ffmpegReady ? 'FFmpeg 已就绪' : 'FFmpeg 未就绪'}
                    </span>
                  </div>
                  {currentFfmpeg?.ffmpeg?.version && <p className="muted">版本：{currentFfmpeg.ffmpeg.version}</p>}
                  {currentFfmpeg?.ffmpeg?.path && <p className="muted">路径：{currentFfmpeg.ffmpeg.path}</p>}
                </div>
                <div className="desktop-dependency-row">
                  <div className="desktop-dependency-heading">
                    <strong>ffprobe</strong>
                    <span className={`badge ${ffprobeReady ? 'badge-done' : 'badge-pending'}`}>
                      {ffprobeReady ? 'ffprobe 已就绪' : 'ffprobe 未就绪'}
                    </span>
                  </div>
                  {currentFfmpeg?.ffprobe?.version && <p className="muted">版本：{currentFfmpeg.ffprobe.version}</p>}
                  {currentFfmpeg?.ffprobe?.path && <p className="muted">路径：{currentFfmpeg.ffprobe.path}</p>}
                </div>
              </div>
              <p className="muted">
                模型配置状态：{modelsReady ? '4 个模型槽位已就绪（文本对话、语音转写、视觉识别、向量嵌入）。' : '尚未配置模型，可先进入工作区，再到「模型设置」中补充。'}
              </p>
              {currentFfmpeg?.downloadConfigured === false && !ffmpegReady && (
                <p className="muted">未配置 FFmpeg 自动下载地址，可手动安装到本机 PATH 后点击「重新检测」。</p>
              )}
              {ffmpegInstalling && (
                <p className="desktop-setup-progress" role="status">
                  <LoaderCircle size={16} aria-hidden="true" className="spin" />
                  正在下载并安装 FFmpeg…{currentFfmpeg?.progressPercent ? ` ${currentFfmpeg.progressPercent}%` : ''}
                </p>
              )}
              {ffmpegMessage && (
                <p className="desktop-setup-success glass" role="status">
                  <CheckCircle2 size={16} aria-hidden="true" />
                  {ffmpegMessage}
                </p>
              )}
              {(ffmpegError || currentFfmpeg?.lastError) && (
                <p className="desktop-setup-warning glass" role="alert">
                  <CircleAlert size={16} aria-hidden="true" />
                  {ffmpegError || currentFfmpeg?.lastError}
                </p>
              )}
              <div className="desktop-dependency-actions">
                {!ffmpegReady && (
                  <button type="button" className="primary" disabled={ffmpegInstalling || ffmpegLoading}
                    onClick={() => void handleInstallFfmpeg()}>
                    {ffmpegInstalling
                      ? <LoaderCircle size={16} aria-hidden="true" className="spin" />
                      : <Sparkles size={16} aria-hidden="true" />}
                    {ffmpegInstalling ? '正在安装 FFmpeg…' : '一键安装 FFmpeg'}
                  </button>
                )}
                <button type="button" disabled={ffmpegLoading || ffmpegInstalling} aria-busy={ffmpegLoading}
                  onClick={() => void refreshFfmpeg()}>
                  <RefreshCw size={16} aria-hidden="true" className={ffmpegLoading ? 'spin' : undefined} />
                  重新检测
                </button>
              </div>
              <p className="muted">若已手动安装 FFmpeg，可点击「重新检测」刷新体检结果。</p>
            </div>
          </section>
        )}

        {completeError && (
          <p className="desktop-setup-warning glass" role="alert">
            <CircleAlert size={16} aria-hidden="true" />
            {completeError}
          </p>
        )}

        <div className="setup-actions desktop-setup-actions">
          {step > 1 && (
            <button type="button" disabled={step2Busy || installing || completing}
              onClick={() => { setCompleteError(''); setStep((current) => (current === 3 ? 2 : 1) as DesktopStep); }}>
              上一步
            </button>
          )}
          <div className="setup-actions-right">
            {step === 1 && (
              <button type="button" className="primary" disabled={starting} onClick={() => void startDesktopSetup()}>
                {starting ? '正在建立本机会话…' : '开始配置'}
              </button>
            )}
            {step === 2 && <>
              <button type="button" disabled={step2Busy} onClick={() => setStep(3)}>
                先跳过，稍后再配
              </button>
              {modelsReady && (
                <button type="button" className="primary" disabled={step2Busy} onClick={() => setStep(3)}>
                  下一步
                </button>
              )}
            </>}
            {step === 3 && (
              <button type="button" className="primary" disabled={completing} onClick={() => void handleComplete()}>
                {completing ? '正在完成向导…' : '完成并进入工作区'}
              </button>
            )}
          </div>
        </div>
      </section>
    </main>
  );
}

export default function SetupWizard(props: SetupWizardProps) {
  if (props.initialStatus?.deployMode === 'desktop') return <DesktopSetupWizard {...props} />;
  return <ClassicSetupWizard {...props} />;
}
