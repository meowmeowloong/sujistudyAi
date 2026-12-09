import { useId, useState } from 'react';
import type { FormEvent } from 'react';
import { GlassSelect } from './GlassSelect';
import { Cloud, Laptop, ShieldCheck, Sparkles } from 'lucide-react';
import { ApiError, initializeSystem } from '../api';
import type {
  ModelCapability,
  ModelSlotPayload,
  SetupInitializePayload,
  SetupInitializeResponse,
  SetupStatus,
} from '../api';
import { errorMessage } from '../lib/formatters';
import { modelCapabilities } from '../lib/models';
import ThemeToggle from './ThemeToggle';
import { Brand } from './Ui';

type Step = 1 | 2 | 3;
type DeployMode = 'local' | 'cloud';
type RegistrationMode = 'off' | 'open' | 'jlu-email';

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

export default function SetupWizard({
  initialStatus,
  onCompleted,
  onAlreadyInitialized,
}: {
  initialStatus?: SetupStatus | null;
  onCompleted: (result: SetupInitializeResponse) => void;
  onAlreadyInitialized?: () => void;
}) {
  const id = useId();
  const [step, setStep] = useState<Step>(1);
  const [deployMode, setDeployMode] = useState<DeployMode>(initialStatus?.deployMode ?? 'local');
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
