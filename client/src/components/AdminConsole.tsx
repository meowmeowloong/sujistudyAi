import { useCallback, useEffect, useId, useRef, useState } from 'react';
import { GlassSelect } from './GlassSelect';
import type { FormEvent, KeyboardEvent } from 'react';
import {
  ArrowLeft,
  ClipboardList,
  RefreshCw,
  Search,
  Shield,
  SlidersHorizontal,
  UserPlus,
  Users,
} from 'lucide-react';
import {
  createAdminUser,
  deleteAdminModel,
  forceLogoutAdminUser,
  getAdminSettings,
  listAdminUsers,
  resetAdminUserPassword,
  resetAdminUserQuota,
  saveAdminModel,
  testAdminModel,
  updateAdminSettings,
  updateAdminUser,
} from '../api';
import type {
  AdminModelPayload,
  AdminSettings,
  AdminUserView,
  ModelCapability,
  ModelConnectivityResult,
} from '../api';
import { errorMessage } from '../lib/formatters';
import { emptyModelSlot, modelCapabilities, normalizeModelSlots } from '../lib/models';
import type { NormalizedModelSlots } from '../lib/models';
import AdminAuditLog from './AdminAuditLog';

const adminTabs = ['users', 'settings', 'audit'] as const;
type AdminTab = (typeof adminTabs)[number];
type QuotaEditMode = 'default' | 'unlimited' | 'custom';
type ModelAction = 'test' | 'save' | 'delete';
type ModelFeedback =
  | { kind: 'success' | 'error'; message: string }
  | { kind: 'probe'; result: ModelConnectivityResult };

function parseDomains(text: string): string[] {
  return Array.from(new Set(
    text
      .split(',')
      .map((item) => item.trim().toLowerCase())
      .filter(Boolean),
  ));
}

function quotaDescription(user: AdminUserView): string {
  if (user.unlimited) {
    if (user.hasOwnChatKey) return `已用 ${user.usedToday} ／ 不限量（自备对话 Key）`;
    if (user.dailyQuotaOverride !== null && user.dailyQuotaOverride < 0) return `已用 ${user.usedToday} ／ 不限量（专属不限）`;
    return `已用 ${user.usedToday} ／ 不限量`;
  }
  const limit = user.effectiveDailyQuota ?? 0;
  const remaining = user.remainingToday ?? Math.max(0, limit - user.usedToday);
  return `已用 ${user.usedToday} ／ ${limit}（剩余 ${remaining}）`;
}

function overrideLabel(override: number | null): string {
  if (override === null) return '跟随全局默认';
  if (override < 0) return '个人不限量（-1）';
  return `个人上限 ${override} 次/天`;
}

export default function AdminConsole({
  currentUserId,
  onBack,
  onSystemChanged,
}: {
  currentUserId: number;
  onBack: () => void;
  onSystemChanged?: () => void;
}) {
  const id = useId();
  const [tab, setTab] = useState<AdminTab>('users');

  // 用户列表与操作状态
  const [queryInput, setQueryInput] = useState('');
  const [query, setQuery] = useState('');
  const [page, setPage] = useState(1);
  const pageSize = 20;
  const [users, setUsers] = useState<AdminUserView[]>([]);
  const [totalUsers, setTotalUsers] = useState(0);
  const [usersLoading, setUsersLoading] = useState(true);
  const [usersError, setUsersError] = useState('');
  const [usersNotice, setUsersNotice] = useState('');
  const [userBusyId, setUserBusyId] = useState<number | null>(null);

  // 新建用户表单
  const [createOpen, setCreateOpen] = useState(false);
  const [createUsername, setCreateUsername] = useState('');
  const [createEmail, setCreateEmail] = useState('');
  const [createPassword, setCreatePassword] = useState('');
  const [createRole, setCreateRole] = useState<'USER' | 'ADMIN'>('USER');
  const [createQuota, setCreateQuota] = useState('');
  const [creating, setCreating] = useState(false);

  // 行内限额编辑与改密
  const [quotaEditor, setQuotaEditor] = useState<{
    user: AdminUserView;
    mode: QuotaEditMode;
    customValue: string;
  } | null>(null);
  const [passwordEditor, setPasswordEditor] = useState<{
    user: AdminUserView;
    password: string;
  } | null>(null);
  const [revokeTarget, setRevokeTarget] = useState<AdminUserView | null>(null);

  // 系统设置与平台共享模型
  const [settings, setSettings] = useState<AdminSettings | null>(null);
  const [settingsLoading, setSettingsLoading] = useState(false);
  const [settingsError, setSettingsError] = useState('');
  const [settingsNotice, setSettingsNotice] = useState('');
  const [savingSettings, setSavingSettings] = useState(false);
  const [deployMode, setDeployMode] = useState<'local' | 'cloud'>('cloud');
  const [registrationMode, setRegistrationMode] = useState<'off' | 'open' | 'jlu-email'>('jlu-email');
  const [domainsText, setDomainsText] = useState('');
  const [defaultDailyQuota, setDefaultDailyQuota] = useState('20');
  const [emailVerifyEnabled, setEmailVerifyEnabled] = useState(false);

  const [systemSlots, setSystemSlots] = useState<NormalizedModelSlots | null>(null);
  const [activeSlot, setActiveSlot] = useState<ModelCapability>('chat');
  const [slotDraft, setSlotDraft] = useState<Partial<AdminModelPayload>>({});
  const [modelPending, setModelPending] = useState<{ action: ModelAction; slot: ModelCapability } | null>(null);
  const [modelFeedback, setModelFeedback] = useState<ModelFeedback | null>(null);
  const slotSelectionVersion = useRef(0);
  const modelOperating = useRef(false);
  const usersAbort = useRef<AbortController | null>(null);
  const settingsAbort = useRef<AbortController | null>(null);

  const loadUsers = useCallback((targetPage: number, targetQuery: string) => {
    usersAbort.current?.abort();
    const controller = new AbortController();
    usersAbort.current = controller;
    setUsersLoading(true);
    setUsersError('');
    void listAdminUsers({ q: targetQuery, page: targetPage, size: pageSize }, controller.signal)
      .then((result) => {
        if (controller.signal.aborted) return;
        setUsers(result.items);
        setTotalUsers(result.total);
        setPage(result.page);
      })
      .catch((cause: unknown) => {
        if (!controller.signal.aborted) setUsersError(errorMessage(cause));
      })
      .finally(() => {
        if (!controller.signal.aborted) setUsersLoading(false);
      });
  }, []);

  const applySettings = useCallback((data: AdminSettings) => {
    setSettings(data);
    setDeployMode(data.deployMode);
    setRegistrationMode(data.registrationMode);
    setDomainsText(data.allowedEmailDomains.join(', '));
    setDefaultDailyQuota(String(data.defaultDailyQuota));
    setEmailVerifyEnabled(data.emailVerifyEnabled === true);
    setSystemSlots(normalizeModelSlots(data.models));
  }, []);

  const loadSettings = useCallback(() => {
    settingsAbort.current?.abort();
    const controller = new AbortController();
    settingsAbort.current = controller;
    setSettingsLoading(true);
    setSettingsError('');
    void getAdminSettings(controller.signal)
      .then((data) => {
        if (!controller.signal.aborted) applySettings(data);
      })
      .catch((cause: unknown) => {
        if (!controller.signal.aborted) setSettingsError(errorMessage(cause));
      })
      .finally(() => {
        if (!controller.signal.aborted) setSettingsLoading(false);
      });
  }, [applySettings]);

  useEffect(() => {
    if (tab === 'users') loadUsers(page, query);
  }, [tab, page, query, loadUsers]);

  useEffect(() => {
    if (tab === 'settings' && !settings && !settingsLoading && !settingsError) {
      loadSettings();
    }
  }, [tab, settings, settingsLoading, settingsError, loadSettings]);

  useEffect(() => () => {
    usersAbort.current?.abort();
    settingsAbort.current?.abort();
  }, []);

  function onAdminTabKeyDown(event: KeyboardEvent<HTMLDivElement>) {
    const index = adminTabs.indexOf(tab);
    const count = adminTabs.length;
    let next: number;
    switch (event.key) {
      case 'ArrowLeft': next = (index + count - 1) % count; break;
      case 'ArrowRight': next = (index + 1) % count; break;
      case 'Home': next = 0; break;
      case 'End': next = count - 1; break;
      default: return;
    }
    event.preventDefault();
    setTab(adminTabs[next]);
    event.currentTarget.querySelectorAll('button')[next]?.focus();
  }

  function handleSearchSubmit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const nextQuery = queryInput.trim();
    if (nextQuery === query && page === 1) {
      loadUsers(1, nextQuery);
    } else {
      setPage(1);
      setQuery(nextQuery);
    }
  }

  async function handleCreateUser(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (creating) return;
    const username = createUsername.trim();
    const email = createEmail.trim();
    if (!username && !email) {
      setUsersError('请至少填写用户名或邮箱。');
      return;
    }
    if (!createPassword.trim()) {
      setUsersError('请填写初始密码。');
      return;
    }
    let dailyQuotaOverride: number | null | undefined;
    if (createQuota.trim()) {
      const parsed = Number(createQuota.trim());
      if (!Number.isInteger(parsed) || parsed < -1) {
        setUsersError('每日限额覆盖须为 -1（不限量）或大于等于 0 的整数。');
        return;
      }
      dailyQuotaOverride = parsed;
    }

    setCreating(true);
    setUsersError('');
    setUsersNotice('');
    try {
      const created = await createAdminUser({
        ...(username ? { username } : {}),
        ...(email ? { email } : {}),
        password: createPassword,
        role: createRole,
        ...(dailyQuotaOverride !== undefined ? { dailyQuotaOverride } : {}),
      });
      setCreateOpen(false);
      setCreateUsername('');
      setCreateEmail('');
      setCreatePassword('');
      setCreateRole('USER');
      setCreateQuota('');
      setUsersNotice(`已创建用户「${created.username}」。`);
      loadUsers(1, query);
    } catch (cause) {
      setUsersError(errorMessage(cause));
    } finally {
      setCreating(false);
    }
  }

  async function toggleUserStatus(user: AdminUserView) {
    if (userBusyId !== null || user.id === currentUserId) return;
    const nextStatus = user.status === 'ACTIVE' ? 'DISABLED' : 'ACTIVE';
    setUserBusyId(user.id);
    setUsersError('');
    setUsersNotice('');
    try {
      const updated = await updateAdminUser(user.id, { status: nextStatus });
      setUsers((current) => current.map((item) => (item.id === updated.id ? updated : item)));
      setUsersNotice(nextStatus === 'DISABLED' ? `已禁用用户「${user.username}」。` : `已启用用户「${user.username}」。`);
    } catch (cause) {
      setUsersError(errorMessage(cause));
    } finally {
      setUserBusyId(null);
    }
  }

  async function changeUserRole(user: AdminUserView, nextRole: 'USER' | 'ADMIN') {
    if (userBusyId !== null || user.role === nextRole) return;
    setUserBusyId(user.id);
    setUsersError('');
    setUsersNotice('');
    try {
      const updated = await updateAdminUser(user.id, { role: nextRole });
      setUsers((current) => current.map((item) => (item.id === updated.id ? updated : item)));
      setUsersNotice(`已将「${user.username}」角色调整为${nextRole === 'ADMIN' ? '管理员' : '普通用户'}。`);
    } catch (cause) {
      setUsersError(errorMessage(cause));
    } finally {
      setUserBusyId(null);
    }
  }

  async function handleResetQuota(user: AdminUserView) {
    if (userBusyId !== null) return;
    setUserBusyId(user.id);
    setUsersError('');
    setUsersNotice('');
    try {
      await resetAdminUserQuota(user.id);
      setUsersNotice(`已清零「${user.username}」今日用量。`);
      loadUsers(page, query);
    } catch (cause) {
      setUsersError(errorMessage(cause));
    } finally {
      setUserBusyId(null);
    }
  }

  function openQuotaEditor(user: AdminUserView) {
    setUsersError('');
    setPasswordEditor(null);
    setRevokeTarget(null);
    let mode: QuotaEditMode = 'default';
    let customValue = String(user.effectiveDailyQuota ?? 20);
    if (user.dailyQuotaOverride !== null) {
      if (user.dailyQuotaOverride < 0) {
        mode = 'unlimited';
      } else {
        mode = 'custom';
        customValue = String(user.dailyQuotaOverride);
      }
    }
    setQuotaEditor({ user, mode, customValue });
  }

  async function submitQuotaEdit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!quotaEditor || userBusyId !== null) return;
    const { user, mode, customValue } = quotaEditor;
    let payload: { clearQuotaOverride?: boolean; dailyQuotaOverride?: number };
    if (mode === 'default') {
      payload = { clearQuotaOverride: true };
    } else if (mode === 'unlimited') {
      payload = { dailyQuotaOverride: -1 };
    } else {
      const parsed = Number(customValue.trim());
      if (!customValue.trim() || !Number.isInteger(parsed) || parsed < 0) {
        setUsersError('自定义每日限额必须为大于等于 0 的整数。');
        return;
      }
      payload = { dailyQuotaOverride: parsed };
    }

    setUserBusyId(user.id);
    setUsersError('');
    setUsersNotice('');
    try {
      const updated = await updateAdminUser(user.id, payload);
      setUsers((current) => current.map((item) => (item.id === updated.id ? updated : item)));
      setQuotaEditor(null);
      setUsersNotice(`已更新「${user.username}」的每日限额。`);
    } catch (cause) {
      setUsersError(errorMessage(cause));
    } finally {
      setUserBusyId(null);
    }
  }

  async function submitPasswordReset(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (!passwordEditor || userBusyId !== null) return;
    if (!passwordEditor.password.trim()) {
      setUsersError('新密码不能为空。');
      return;
    }
    setUserBusyId(passwordEditor.user.id);
    setUsersError('');
    setUsersNotice('');
    try {
      const result = await resetAdminUserPassword(passwordEditor.user.id, passwordEditor.password);
      const username = passwordEditor.user.username;
      setPasswordEditor(null);
      setUsersNotice(result?.selfSessionRefreshed
        ? `已重置「${username}」的登录密码，当前窗口已更新登录凭证，此前的历史登录会话已全部作废。`
        : `已重置「${username}」的登录密码。`);
    } catch (cause) {
      setUsersError(errorMessage(cause));
    } finally {
      setUserBusyId(null);
    }
  }

  async function confirmForceLogout() {
    if (!revokeTarget || userBusyId !== null) return;
    const { id: userId, username } = revokeTarget;
    setUserBusyId(userId);
    setUsersError('');
    setUsersNotice('');
    try {
      await forceLogoutAdminUser(userId);
      setRevokeTarget(null);
      setUsersNotice(`已将「${username}」强制下线。`);
      if (userId === currentUserId) onSystemChanged?.();
    } catch (cause) {
      setUsersError(errorMessage(cause));
    } finally {
      setUserBusyId(null);
    }
  }

  async function handleSaveSettings(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (savingSettings) return;
    const quotaNum = Number(defaultDailyQuota.trim());
    if (!defaultDailyQuota.trim() || !Number.isInteger(quotaNum) || quotaNum < 0) {
      setSettingsError('默认每日免费额度必须为大于等于 0 的整数。');
      return;
    }
    setSavingSettings(true);
    setSettingsError('');
    setSettingsNotice('');
    try {
      const updated = await updateAdminSettings({
        deployMode,
        registrationMode,
        allowedEmailDomains: parseDomains(domainsText),
        defaultDailyQuota: quotaNum,
        emailVerifyEnabled,
      });
      applySettings(updated);
      setSettingsNotice('已保存系统设置。');
      onSystemChanged?.();
    } catch (cause) {
      setSettingsError(errorMessage(cause));
    } finally {
      setSavingSettings(false);
    }
  }

  function selectModelSlot(next: ModelCapability) {
    if (next === activeSlot) return;
    slotSelectionVersion.current += 1;
    setActiveSlot(next);
    setSlotDraft({});
    setModelFeedback(null);
  }

  function onModelTabKeyDown(event: KeyboardEvent<HTMLDivElement>) {
    const count = modelCapabilities.length;
    const index = modelCapabilities.findIndex(({ slot }) => slot === activeSlot);
    let next: number;
    switch (event.key) {
      case 'ArrowLeft': next = (index + count - 1) % count; break;
      case 'ArrowRight': next = (index + 1) % count; break;
      case 'Home': next = 0; break;
      case 'End': next = count - 1; break;
      default: return;
    }
    event.preventDefault();
    selectModelSlot(modelCapabilities[next].slot);
    event.currentTarget.querySelectorAll('button')[next]?.focus();
  }

  function editSlotField(field: keyof AdminModelPayload, value: string) {
    setSlotDraft((current) => ({ ...current, [field]: value }));
    setModelFeedback(null);
  }

  const activeSlotConfig = systemSlots?.[activeSlot];
  const slotFields: AdminModelPayload = {
    baseUrl: slotDraft.baseUrl ?? activeSlotConfig?.baseUrl ?? '',
    model: slotDraft.model ?? activeSlotConfig?.model ?? '',
    apiKey: slotDraft.apiKey ?? '',
  };
  const modelBusy = modelPending !== null;
  const activeModelAction = modelPending?.slot === activeSlot ? modelPending.action : null;

  async function runModelAction(action: ModelAction) {
    if (!activeSlotConfig || modelOperating.current || (action === 'delete' && !activeSlotConfig.configured)) return;
    const targetSlot = activeSlot;
    const version = slotSelectionVersion.current;
    modelOperating.current = true;
    setModelPending({ action, slot: targetSlot });
    setModelFeedback(null);

    function show(feedback: ModelFeedback) {
      if (slotSelectionVersion.current === version) setModelFeedback(feedback);
    }

    try {
      const payload: AdminModelPayload = {
        baseUrl: slotFields.baseUrl.trim(),
        model: slotFields.model.trim(),
        apiKey: slotFields.apiKey?.trim() ?? '',
      };
      if (action === 'test') {
        const result = await testAdminModel(targetSlot, payload);
        show({ kind: 'probe', result });
        return;
      }

      if (action === 'save') {
        const nextSlots = await saveAdminModel(targetSlot, payload);
        setSystemSlots(normalizeModelSlots(nextSlots));
        if (slotSelectionVersion.current === version) setSlotDraft({});
        onSystemChanged?.();
        show({ kind: 'success', message: '已保存平台默认模型配置。' });
      } else {
        await deleteAdminModel(targetSlot);
        setSystemSlots((current) => (current ? { ...current, [targetSlot]: emptyModelSlot } : current));
        if (slotSelectionVersion.current === version) setSlotDraft({});
        onSystemChanged?.();
        show({ kind: 'success', message: '已清除平台默认模型配置。' });
      }
    } catch (cause) {
      show({ kind: 'error', message: errorMessage(cause) });
    } finally {
      modelOperating.current = false;
      setModelPending(null);
    }
  }

  const totalPages = Math.max(1, Math.ceil(totalUsers / pageSize));
  const modelFeedbackFailed = modelFeedback?.kind === 'error'
    || (modelFeedback?.kind === 'probe' && !modelFeedback.result.ok);
  const slotFormId = `${id}-slot-${activeSlot}`;

  return (
    <section className="admin-console" aria-labelledby={`${id}-title`}>
      <header className="workspace-heading admin-header">
        <div>
          <p className="workspace-label"><Shield size={14} aria-hidden="true" />管理员后台</p>
          <h1 id={`${id}-title`}>系统与用户管理</h1>
          <p className="muted">管理云端注册规则、每日额度、用户状态以及平台共享默认模型。</p>
        </div>
        <button type="button" onClick={onBack}>
          <ArrowLeft size={16} aria-hidden="true" />返回学习工作区
        </button>
      </header>

      <div className="tabs admin-tabs" role="tablist" aria-label="管理后台栏目" onKeyDown={onAdminTabKeyDown}>
        <button
          type="button"
          role="tab"
          id={`${id}-users-tab`}
          aria-selected={tab === 'users'}
          aria-controls={`${id}-users-panel`}
          tabIndex={tab === 'users' ? 0 : -1}
          onClick={() => setTab('users')}
        >
          <Users size={16} aria-hidden="true" />用户与额度管理
        </button>
        <button
          type="button"
          role="tab"
          id={`${id}-settings-tab`}
          aria-selected={tab === 'settings'}
          aria-controls={`${id}-settings-panel`}
          tabIndex={tab === 'settings' ? 0 : -1}
          onClick={() => setTab('settings')}
        >
          <SlidersHorizontal size={16} aria-hidden="true" />系统设置与默认模型
        </button>
        <button type="button" role="tab" id={`${id}-audit-tab`} aria-selected={tab === 'audit'}
          aria-controls={`${id}-audit-panel`} tabIndex={tab === 'audit' ? 0 : -1} onClick={() => setTab('audit')}>
          <ClipboardList size={16} aria-hidden="true" />操作审计
        </button>
      </div>

      <div
        role="tabpanel"
        id={`${id}-users-panel`}
        aria-labelledby={`${id}-users-tab`}
        hidden={tab !== 'users'}
        className="admin-panel-stack"
      >
        {tab === 'users' && (
          <>
            <div className="panel admin-toolbar">
              <form className="admin-search-form" onSubmit={handleSearchSubmit}>
                <div className="material-search">
                  <Search size={16} aria-hidden="true" />
                  <input
                    type="search"
                    aria-label="搜索用户"
                    placeholder="按用户名或邮箱搜索…"
                    value={queryInput}
                    onChange={(event) => setQueryInput(event.target.value)}
                  />
                </div>
                <button type="submit" disabled={usersLoading}>搜索</button>
                {query && (
                  <button
                    type="button"
                    disabled={usersLoading}
                    onClick={() => {
                      setQueryInput('');
                      setPage(1);
                      setQuery('');
                    }}
                  >
                    清空
                  </button>
                )}
              </form>
              <div className="account-actions">
                <button type="button" disabled={usersLoading} onClick={() => loadUsers(page, query)}>
                  <RefreshCw size={15} aria-hidden="true" />刷新
                </button>
                <button
                  type="button"
                  className="primary"
                  aria-expanded={createOpen}
                  onClick={() => {
                    setCreateOpen((open) => !open);
                    setUsersError('');
                  }}
                >
                  <UserPlus size={15} aria-hidden="true" />新建用户
                </button>
              </div>
            </div>

            {createOpen && (
              <form className="panel admin-subpanel account-form" onSubmit={handleCreateUser}>
                <h2>新建用户</h2>
                <div className="admin-form-grid">
                  <div>
                    <label htmlFor={`${id}-create-username`}>用户名（与邮箱至少填一项）</label>
                    <input
                      id={`${id}-create-username`}
                      value={createUsername}
                      disabled={creating}
                      onChange={(event) => setCreateUsername(event.target.value)}
                    />
                  </div>
                  <div>
                    <label htmlFor={`${id}-create-email`}>邮箱</label>
                    <input
                      id={`${id}-create-email`}
                      type="email"
                      value={createEmail}
                      disabled={creating}
                      onChange={(event) => setCreateEmail(event.target.value)}
                    />
                  </div>
                  <div>
                    <label htmlFor={`${id}-create-password`}>初始密码</label>
                    <input
                      id={`${id}-create-password`}
                      type="password"
                      value={createPassword}
                      required
                      disabled={creating}
                      onChange={(event) => setCreatePassword(event.target.value)}
                    />
                  </div>
                  <div>
                    <label htmlFor={`${id}-create-role`}>角色</label>
                    <GlassSelect
                      id={`${id}-create-role`}
                      aria-label="角色"
                      value={createRole}
                      disabled={creating}
                      options={[
                        { value: 'USER', label: '普通用户（USER）' },
                        { value: 'ADMIN', label: '管理员（ADMIN）' },
                      ]}
                      onChange={(value) => setCreateRole(value as 'USER' | 'ADMIN')}
                    />
                  </div>
                  <div>
                    <label htmlFor={`${id}-create-quota`}>每日限额覆盖（可选）</label>
                    <input
                      id={`${id}-create-quota`}
                      type="number"
                      min={-1}
                      placeholder="留空跟随全局，-1 不限量"
                      value={createQuota}
                      disabled={creating}
                      onChange={(event) => setCreateQuota(event.target.value)}
                    />
                  </div>
                </div>
                <div className="account-actions">
                  <button type="submit" className="primary" disabled={creating}>
                    {creating ? '正在创建…' : '确认创建'}
                  </button>
                  <button type="button" disabled={creating} onClick={() => setCreateOpen(false)}>
                    取消
                  </button>
                </div>
              </form>
            )}

            {usersError && <p className="error" role="alert">{usersError}</p>}
            {usersNotice && <p className="admin-notice" role="status">{usersNotice}</p>}

            {quotaEditor && (
              <form className="panel admin-subpanel account-form" onSubmit={submitQuotaEdit}>
                <h2>修改每日限额：{quotaEditor.user.username}</h2>
                <div className="admin-quota-modes">
                  <label className="ilearn-radio-option">
                    <input
                      type="radio"
                      name="quotaMode"
                      checked={quotaEditor.mode === 'default'}
                      onChange={() => setQuotaEditor((current) => current && { ...current, mode: 'default' })}
                    />
                    跟随全局默认
                  </label>
                  <label className="ilearn-radio-option">
                    <input
                      type="radio"
                      name="quotaMode"
                      checked={quotaEditor.mode === 'unlimited'}
                      onChange={() => setQuotaEditor((current) => current && { ...current, mode: 'unlimited' })}
                    />
                    不限量（-1）
                  </label>
                  <label className="ilearn-radio-option">
                    <input
                      type="radio"
                      name="quotaMode"
                      checked={quotaEditor.mode === 'custom'}
                      onChange={() => setQuotaEditor((current) => current && { ...current, mode: 'custom' })}
                    />
                    自定义次数
                  </label>
                </div>
                {quotaEditor.mode === 'custom' && (
                  <div className="admin-inline-field">
                    <label htmlFor={`${id}-quota-custom`}>每日可用次数</label>
                    <input
                      id={`${id}-quota-custom`}
                      type="number"
                      min={0}
                      step={1}
                      value={quotaEditor.customValue}
                      onChange={(event) => setQuotaEditor((current) => current && {
                        ...current,
                        customValue: event.target.value,
                      })}
                    />
                  </div>
                )}
                <div className="account-actions">
                  <button type="submit" className="primary" disabled={userBusyId !== null}>保存限额</button>
                  <button type="button" disabled={userBusyId !== null} onClick={() => setQuotaEditor(null)}>取消</button>
                </div>
              </form>
            )}

            {passwordEditor && (
              <form className="panel admin-subpanel account-form" onSubmit={submitPasswordReset}>
                <h2>重置密码：{passwordEditor.user.username}</h2>
                <div className="admin-inline-field">
                  <label htmlFor={`${id}-reset-password`}>新密码</label>
                  <input
                    id={`${id}-reset-password`}
                    type="password"
                    value={passwordEditor.password}
                    required
                    onChange={(event) => setPasswordEditor((current) => current && {
                      ...current,
                      password: event.target.value,
                    })}
                  />
                </div>
                <div className="account-actions">
                  <button type="submit" className="primary" disabled={userBusyId !== null}>确认重置</button>
                  <button type="button" disabled={userBusyId !== null} onClick={() => setPasswordEditor(null)}>取消</button>
                </div>
              </form>
            )}

            {revokeTarget && <section className="panel admin-subpanel" aria-labelledby={`${id}-revoke-heading`}>
              <h2 id={`${id}-revoke-heading`}>强制下线：{revokeTarget.username}</h2>
              <p className="muted">该账号在所有设备上的登录会话将失效。</p>
              <div className="account-actions">
                <button type="button" className="danger-action" disabled={userBusyId !== null}
                  onClick={() => void confirmForceLogout()}>确认强制下线</button>
                <button type="button" disabled={userBusyId !== null} onClick={() => setRevokeTarget(null)}>取消</button>
              </div>
            </section>}

            <div className="panel admin-table-panel">
              {usersLoading && users.length === 0 ? (
                <p role="status">正在加载用户列表…</p>
              ) : users.length === 0 ? (
                <p className="muted">没有匹配的用户记录。</p>
              ) : (
                <div className="admin-table-wrap">
                  <table className="admin-table">
                    <thead>
                      <tr>
                        <th scope="col">用户</th>
                        <th scope="col">角色</th>
                        <th scope="col">状态</th>
                        <th scope="col">今日用量 ／ 限额</th>
                        <th scope="col">自备 Key</th>
                        <th scope="col">操作</th>
                      </tr>
                    </thead>
                    <tbody>
                      {users.map((user) => {
                        const isSelf = user.id === currentUserId;
                        const active = user.status === 'ACTIVE';
                        const rowBusy = userBusyId === user.id;
                        return (
                          <tr key={user.id}>
                            <td>
                              <div className="admin-user-cell">
                                <strong>
                                  {user.username}
                                  {isSelf && <span className="badge badge-active">当前账号</span>}
                                </strong>
                                {user.email && <span className="muted">{user.email}</span>}
                              </div>
                            </td>
                            <td>
                              <GlassSelect
                                className="admin-role-select"
                                aria-label={`${user.username} 角色`}
                                value={user.role}
                                disabled={rowBusy || isSelf}
                                options={[
                                  { value: 'USER', label: '普通用户' },
                                  { value: 'ADMIN', label: '管理员' },
                                ]}
                                onChange={(value) => void changeUserRole(user, value as 'USER' | 'ADMIN')}
                              />
                            </td>
                            <td>
                              <span className={`badge ${active ? 'badge-done' : 'badge-failed'}`}>
                                {active ? '正常' : '已禁用'}
                              </span>
                            </td>
                            <td>
                              <div className="admin-quota-cell">
                                <span>{quotaDescription(user)}</span>
                                <span className="muted">{overrideLabel(user.dailyQuotaOverride)}</span>
                              </div>
                            </td>
                            <td>
                              <span className={`badge ${user.hasOwnChatKey ? 'badge-done' : ''}`}>
                                {user.hasOwnChatKey ? '已配置' : '未配置'}
                              </span>
                            </td>
                            <td>
                              <div className="admin-row-actions">
                                <button
                                  type="button"
                                  className="button-small"
                                  disabled={rowBusy}
                                  onClick={() => openQuotaEditor(user)}
                                >
                                  修改限额
                                </button>
                                <button
                                  type="button"
                                  className="button-small"
                                  disabled={rowBusy}
                                  onClick={() => void handleResetQuota(user)}
                                >
                                  清零今日用量
                                </button>
                                <button
                                  type="button"
                                  className={`button-small${active ? ' danger-action' : ''}`}
                                  disabled={rowBusy || isSelf}
                                  title={isSelf ? '不能禁用当前登录的管理员账号' : undefined}
                                  onClick={() => void toggleUserStatus(user)}
                                >
                                  {active ? '禁用' : '启用'}
                                </button>
                                <button
                                  type="button"
                                  className="button-small"
                                  disabled={rowBusy}
                                  onClick={() => {
                                    setQuotaEditor(null);
                                    setRevokeTarget(null);
                                    setUsersError('');
                                    setPasswordEditor({ user, password: '' });
                                  }}
                                >
                                  重置密码
                                </button>
                                <button type="button" className="button-small danger-action" disabled={rowBusy}
                                  onClick={() => {
                                    setQuotaEditor(null);
                                    setPasswordEditor(null);
                                    setUsersError('');
                                    setUsersNotice('');
                                    setRevokeTarget(user);
                                  }}>强制下线</button>
                              </div>
                            </td>
                          </tr>
                        );
                      })}
                    </tbody>
                  </table>
                </div>
              )}

              <div className="admin-pagination">
                <span className="muted">共 {totalUsers} 位用户 · 第 {page} ／ {totalPages} 页</span>
                <div className="account-actions">
                  <button
                    type="button"
                    disabled={page <= 1 || usersLoading}
                    onClick={() => setPage((value) => Math.max(1, value - 1))}
                  >
                    上一页
                  </button>
                  <button
                    type="button"
                    disabled={page >= totalPages || usersLoading}
                    onClick={() => setPage((value) => Math.min(totalPages, value + 1))}
                  >
                    下一页
                  </button>
                </div>
              </div>
            </div>
          </>
        )}
      </div>

      <div
        role="tabpanel"
        id={`${id}-settings-panel`}
        aria-labelledby={`${id}-settings-tab`}
        hidden={tab !== 'settings'}
        className="admin-panel-stack"
      >
        {tab === 'settings' && (
          <>
            {settingsLoading && !settings && <p role="status">正在加载系统设置…</p>}
            {settingsError && (
              <div className="setup-error-box" role="alert">
                <p className="error">{settingsError}</p>
                {!settings && (
                  <button type="button" disabled={settingsLoading} onClick={loadSettings}>
                    重试加载
                  </button>
                )}
              </div>
            )}
            {settingsNotice && <p className="admin-notice" role="status">{settingsNotice}</p>}

            {settings && (
              <div className="admin-settings-grid">
                <form className="panel account-form" onSubmit={handleSaveSettings}>
                  <h2>系统运行与注册规则</h2>

                  <label htmlFor={`${id}-deploy-mode`}>部署形态</label>
                  <GlassSelect
                    id={`${id}-deploy-mode`}
                    aria-label="部署形态"
                    value={deployMode}
                    disabled={savingSettings}
                    options={[
                      { value: 'local', label: '本地个人版（免限额、开放本地录播导入）' },
                      { value: 'cloud', label: '云端多用户版（启用每日额度与注册管理）' },
                    ]}
                    onChange={(value) => {
                      setDeployMode(value as 'local' | 'cloud');
                      setSettingsNotice('');
                    }}
                  />

                  <label htmlFor={`${id}-reg-mode`}>注册模式</label>
                  <GlassSelect
                    id={`${id}-reg-mode`}
                    aria-label="注册模式"
                    value={registrationMode}
                    disabled={savingSettings}
                    options={[
                      { value: 'jlu-email', label: '邮箱注册（邮件验证码）' },
                      { value: 'open', label: '开放注册' },
                      { value: 'off', label: '关闭注册' },
                    ]}
                    onChange={(value) => {
                      setRegistrationMode(value as 'off' | 'open' | 'jlu-email');
                      setSettingsNotice('');
                    }}
                  />

                  <label htmlFor={`${id}-allowed-domains`}>允许邮箱域名（英文逗号分隔，留空表示不限制）</label>
                  <input
                    id={`${id}-allowed-domains`}
                    value={domainsText}
                    placeholder="jlu.edu.cn"
                    disabled={savingSettings}
                    onChange={(event) => {
                      setDomainsText(event.target.value);
                      setSettingsNotice('');
                    }}
                  />

                  <label htmlFor={`${id}-default-quota`}>默认每日免费额度</label>
                  <input
                    id={`${id}-default-quota`}
                    type="number"
                    min={0}
                    step={1}
                    value={defaultDailyQuota}
                    disabled={savingSettings}
                    onChange={(event) => {
                      setDefaultDailyQuota(event.target.value);
                      setSettingsNotice('');
                    }}
                  />

                  <label className="account-checkbox">
                    <input type="checkbox" checked={emailVerifyEnabled} disabled={savingSettings}
                      onChange={(event) => {
                        setEmailVerifyEnabled(event.target.checked);
                        setSettingsNotice('');
                      }} />
                    启用注册邮箱验证码
                  </label>

                  <div className="account-actions">
                    <button type="submit" className="primary" disabled={savingSettings}>
                      {savingSettings ? '正在保存…' : '保存系统设置'}
                    </button>
                    <button type="button" disabled={settingsLoading || savingSettings} onClick={loadSettings}>
                      重新读取
                    </button>
                  </div>
                </form>

                {systemSlots && (
                  <section className="panel admin-models-card" aria-labelledby={`${id}-models-title`}>
                    <h2 id={`${id}-models-title`}>平台共享默认模型（四槽位）</h2>
                    <p className="muted">
                      所有未自备个人模型的用户将自动使用此处配置的平台默认模型；本地模式下也作为个人默认兜底。
                    </p>

                    <div className="settings-tabs" role="tablist" aria-label="平台默认模型能力" onKeyDown={onModelTabKeyDown}>
                      {modelCapabilities.map(({ slot: capability, title, description }) => {
                        const tabId = `${id}-sys-${capability}`;
                        const configured = systemSlots[capability].configured;
                        return (
                          <button
                            key={capability}
                            type="button"
                            className="settings-tab"
                            role="tab"
                            id={`${tabId}-tab`}
                            aria-label={title}
                            aria-selected={capability === activeSlot}
                            aria-controls={`${tabId}-panel`}
                            tabIndex={capability === activeSlot ? 0 : -1}
                            onClick={() => selectModelSlot(capability)}
                          >
                            <span>{title}</span>
                            <span className="settings-tab-description">{description}</span>
                            <span className={`badge settings-slot-badge${configured ? ' badge-done' : ''}`}>
                              {configured ? '已配置' : '未配置'}
                            </span>
                          </button>
                        );
                      })}
                    </div>

                    {activeSlotConfig && (
                      <form
                        className="account-form settings-form"
                        method="post"
                        autoComplete="off"
                        onSubmit={(event) => {
                          event.preventDefault();
                          void runModelAction('save');
                        }}
                      >
                        <label htmlFor={`${slotFormId}-base-url`}>模型地址</label>
                        <input
                          id={`${slotFormId}-base-url`}
                          name="baseUrl"
                          type="url"
                          value={slotFields.baseUrl}
                          required
                          readOnly={modelBusy}
                          onChange={(event) => editSlotField('baseUrl', event.target.value)}
                        />

                        <label htmlFor={`${slotFormId}-model`}>模型名称</label>
                        <input
                          id={`${slotFormId}-model`}
                          name="model"
                          value={slotFields.model}
                          required
                          readOnly={modelBusy}
                          onChange={(event) => editSlotField('model', event.target.value)}
                        />

                        <label htmlFor={`${slotFormId}-api-key`}>API Key</label>
                        <input
                          id={`${slotFormId}-api-key`}
                          name="apiKey"
                          type="password"
                          autoComplete="off"
                          value={slotFields.apiKey ?? ''}
                          placeholder={activeSlotConfig.keyMask ?? undefined}
                          required={!activeSlotConfig.configured}
                          readOnly={modelBusy}
                          onChange={(event) => editSlotField('apiKey', event.target.value)}
                        />
                        {activeSlotConfig.configured && (
                          <p className="muted">留空可保留已保存的 API Key。</p>
                        )}

                        <div className="account-actions">
                          <button
                            type="button"
                            aria-disabled={modelBusy}
                            onClick={(event) => {
                              if (!modelOperating.current && event.currentTarget.form?.reportValidity()) {
                                void runModelAction('test');
                              }
                            }}
                          >
                            {activeModelAction === 'test' ? '正在测试…' : '测试连接'}
                          </button>
                          <button type="submit" className="primary" aria-disabled={modelBusy}>
                            {activeModelAction === 'save' ? '正在保存…' : '保存配置'}
                          </button>
                          <button
                            type="button"
                            aria-disabled={modelBusy || !activeSlotConfig.configured}
                            onClick={() => void runModelAction('delete')}
                          >
                            {activeModelAction === 'delete' ? '正在恢复…' : '恢复默认'}
                          </button>
                        </div>
                      </form>
                    )}

                    {modelFeedback && (
                      <div
                        className={`settings-probe ${modelFeedbackFailed ? 'settings-probe-error' : 'settings-probe-success'}`}
                        role={modelFeedbackFailed ? 'alert' : 'status'}
                      >
                        {modelFeedback.kind === 'probe' ? (
                          <>
                            <div className="settings-probe-heading">
                              <strong>{modelFeedback.result.ok ? '连接成功' : '连接失败'}</strong>
                              <span>{modelFeedback.result.latencyMs} ms</span>
                            </div>
                            <p>{modelFeedback.result.message}</p>
                          </>
                        ) : (
                          modelFeedback.message
                        )}
                      </div>
                    )}
                  </section>
                )}
              </div>
            )}
          </>
        )}
      </div>
      <div role="tabpanel" id={`${id}-audit-panel`} aria-labelledby={`${id}-audit-tab`}
        hidden={tab !== 'audit'} className="admin-panel-stack">
        {tab === 'audit' && <AdminAuditLog />}
      </div>
    </section>
  );
}
