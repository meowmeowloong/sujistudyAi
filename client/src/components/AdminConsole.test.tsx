import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { getPreviewToken, refreshPreviewToken, setToken } from '../api';
import type { AdminSettings, AdminUserView, ModelSlotsConfig } from '../api';
import App from '../App';
import AdminConsole from './AdminConsole';

const fetchMock = vi.fn<typeof fetch>();

function jsonResponse(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

const adminUser: AdminUserView = {
  id: 1,
  username: 'root-admin',
  email: 'admin@jlu.edu.cn',
  role: 'ADMIN',
  status: 'ACTIVE',
  dailyQuotaOverride: null,
  effectiveDailyQuota: 20,
  usedToday: 2,
  remainingToday: 18,
  unlimited: false,
  hasOwnChatKey: false,
  createdAt: '2026-12-01T10:00:00',
};

const studentUser: AdminUserView = {
  id: 2,
  username: 'alice',
  email: 'alice@jlu.edu.cn',
  role: 'USER',
  status: 'ACTIVE',
  dailyQuotaOverride: null,
  effectiveDailyQuota: 20,
  usedToday: 5,
  remainingToday: 15,
  unlimited: false,
  hasOwnChatKey: false,
  createdAt: '2026-12-01T11:00:00',
};

const emptySlot = { configured: false, baseUrl: null, model: null, keyMask: null };

const sampleSlots: ModelSlotsConfig = {
  chat: { configured: true, baseUrl: 'https://chat.example/v1', model: 'mimo-flash', keyMask: 'sk-***123' },
  asr: emptySlot,
  ocr: emptySlot,
  embedding: emptySlot,
};

const sampleSettings: AdminSettings = {
  deployMode: 'cloud',
  registrationMode: 'jlu-email',
  allowedEmailDomains: ['jlu.edu.cn'],
  defaultDailyQuota: 20,
  emailVerifyEnabled: false,
  models: sampleSlots,
};

beforeEach(() => {
  fetchMock.mockReset();
  vi.stubGlobal('fetch', fetchMock);
});

afterEach(() => {
  localStorage.removeItem('sujistudy.token');
  vi.unstubAllGlobals();
});

describe('AdminConsole 管理后台', () => {
  it('展示用户列表、保护当前账号不被禁用，并支持搜索、分页与新建用户', async () => {
    fetchMock
      .mockResolvedValueOnce(jsonResponse({ items: [adminUser, studentUser], total: 25, page: 1, size: 20 }))
      .mockResolvedValueOnce(jsonResponse({ items: [studentUser], total: 1, page: 2, size: 20 }))
      .mockResolvedValueOnce(jsonResponse({ items: [studentUser], total: 1, page: 1, size: 20 }))
      .mockResolvedValueOnce(jsonResponse({
        ...studentUser,
        id: 3,
        username: 'bob',
        email: 'bob@jlu.edu.cn',
        dailyQuotaOverride: 50,
        effectiveDailyQuota: 50,
        usedToday: 0,
        remainingToday: 50,
      }, 201))
      .mockResolvedValueOnce(jsonResponse({ items: [studentUser], total: 1, page: 1, size: 20 }));

    const onBack = vi.fn();
    render(<AdminConsole currentUserId={1} onBack={onBack} />);

    expect(await screen.findByText('root-admin')).toBeVisible();
    const rootRow = screen.getByText('root-admin').closest('tr')!;
    expect(within(rootRow).getByText('当前账号')).toBeVisible();
    expect(within(rootRow).getByRole('button', { name: '禁用' })).toBeDisabled();

    // 分页翻页
    fireEvent.click(screen.getByRole('button', { name: '下一页' }));
    await waitFor(() => expect(fetchMock).toHaveBeenNthCalledWith(
      2,
      '/api/admin/users?page=2&size=20',
      expect.anything(),
    ));

    // 搜索关键词并重置回第 1 页
    fireEvent.change(screen.getByRole('searchbox', { name: '搜索用户' }), { target: { value: 'alice' } });
    fireEvent.click(screen.getByRole('button', { name: '搜索' }));
    await waitFor(() => expect(fetchMock).toHaveBeenNthCalledWith(
      3,
      '/api/admin/users?q=alice&page=1&size=20',
      expect.anything(),
    ));

    // 新建用户
    fireEvent.click(screen.getByRole('button', { name: '新建用户' }));
    fireEvent.change(screen.getByLabelText('用户名（与邮箱至少填一项）'), { target: { value: 'bob' } });
    fireEvent.change(screen.getByLabelText('邮箱'), { target: { value: 'bob@jlu.edu.cn' } });
    fireEvent.change(screen.getByLabelText('初始密码'), { target: { value: 'bob-pass-123' } });
    fireEvent.change(screen.getByLabelText('每日限额覆盖（可选）'), { target: { value: '50' } });
    fireEvent.click(screen.getByRole('button', { name: '确认创建' }));

    expect(await screen.findByText('已创建用户「bob」。')).toBeVisible();
    expect(fetchMock).toHaveBeenNthCalledWith(4, '/api/admin/users', expect.objectContaining({
      method: 'POST',
      body: JSON.stringify({
        username: 'bob',
        email: 'bob@jlu.edu.cn',
        password: 'bob-pass-123',
        role: 'USER',
        dailyQuotaOverride: 50,
      }),
    }));

    fireEvent.click(screen.getByRole('button', { name: '返回学习工作区' }));
    expect(onBack).toHaveBeenCalledOnce();
  });

  it('支持修改用户每日限额（自定义/不限量/恢复全局）、清零今日用量、禁用启用与重置密码', async () => {
    fetchMock
      .mockResolvedValueOnce(jsonResponse({ items: [studentUser], total: 1, page: 1, size: 20 }))
      // 1. 自定义限额 50
      .mockResolvedValueOnce(jsonResponse({
        ...studentUser,
        dailyQuotaOverride: 50,
        effectiveDailyQuota: 50,
        remainingToday: 45,
      }))
      // 2. 设为不限量 -1
      .mockResolvedValueOnce(jsonResponse({
        ...studentUser,
        dailyQuotaOverride: -1,
        effectiveDailyQuota: null,
        unlimited: true,
      }))
      // 3. 恢复跟随全局默认
      .mockResolvedValueOnce(jsonResponse(studentUser))
      // 4. 清零今日用量 + 刷新列表
      .mockResolvedValueOnce(new Response(null, { status: 204 }))
      .mockResolvedValueOnce(jsonResponse({ items: [{ ...studentUser, usedToday: 0, remainingToday: 20 }], total: 1, page: 1, size: 20 }))
      // 5. 禁用用户
      .mockResolvedValueOnce(jsonResponse({ ...studentUser, status: 'DISABLED' }))
      // 6. 重置密码
      .mockResolvedValueOnce(new Response(null, { status: 204 }));

    render(<AdminConsole currentUserId={1} onBack={vi.fn()} />);
    expect(await screen.findByText('alice')).toBeVisible();

    // 自定义限额
    fireEvent.click(screen.getByRole('button', { name: '修改限额' }));
    fireEvent.click(screen.getByRole('radio', { name: '自定义次数' }));
    fireEvent.change(screen.getByLabelText('每日可用次数'), { target: { value: '50' } });
    fireEvent.click(screen.getByRole('button', { name: '保存限额' }));
    expect(await screen.findByText('已更新「alice」的每日限额。')).toBeVisible();
    expect(fetchMock).toHaveBeenNthCalledWith(2, '/api/admin/users/2', expect.objectContaining({
      method: 'PATCH',
      body: JSON.stringify({ dailyQuotaOverride: 50 }),
    }));

    // 设为不限量 (-1)
    fireEvent.click(screen.getByRole('button', { name: '修改限额' }));
    fireEvent.click(screen.getByRole('radio', { name: '不限量（-1）' }));
    fireEvent.click(screen.getByRole('button', { name: '保存限额' }));
    await waitFor(() => expect(fetchMock).toHaveBeenNthCalledWith(3, '/api/admin/users/2', expect.objectContaining({
      method: 'PATCH',
      body: JSON.stringify({ dailyQuotaOverride: -1 }),
    })));

    // 恢复跟随全局默认
    fireEvent.click(screen.getByRole('button', { name: '修改限额' }));
    fireEvent.click(screen.getByRole('radio', { name: '跟随全局默认' }));
    fireEvent.click(screen.getByRole('button', { name: '保存限额' }));
    await waitFor(() => expect(fetchMock).toHaveBeenNthCalledWith(4, '/api/admin/users/2', expect.objectContaining({
      method: 'PATCH',
      body: JSON.stringify({ clearQuotaOverride: true }),
    })));

    // 清零今日用量
    fireEvent.click(screen.getByRole('button', { name: '清零今日用量' }));
    expect(await screen.findByText('已清零「alice」今日用量。')).toBeVisible();
    expect(fetchMock).toHaveBeenNthCalledWith(5, '/api/admin/users/2/quota/reset', expect.objectContaining({ method: 'POST' }));

    // 禁用账号
    fireEvent.click(screen.getByRole('button', { name: '禁用' }));
    expect(await screen.findByText('已禁用用户「alice」。')).toBeVisible();
    expect(fetchMock).toHaveBeenNthCalledWith(7, '/api/admin/users/2', expect.objectContaining({
      method: 'PATCH',
      body: JSON.stringify({ status: 'DISABLED' }),
    }));

    // 重置密码
    fireEvent.click(screen.getByRole('button', { name: '重置密码' }));
    fireEvent.change(screen.getByLabelText('新密码'), { target: { value: 'new-secret-999' } });
    fireEvent.click(screen.getByRole('button', { name: '确认重置' }));
    expect(await screen.findByText('已重置「alice」的登录密码。')).toBeVisible();
    expect(fetchMock).toHaveBeenNthCalledWith(8, '/api/admin/users/2/password', expect.objectContaining({
      method: 'POST',
      body: JSON.stringify({ password: 'new-secret-999' }),
    }));
  });

  it('重置自己的密码时保留管理后台并刷新登录和预览凭证', async () => {
    setToken('previous-session', 'previous-preview');
    let resolveReset!: (response: Response) => void;
    fetchMock.mockImplementation(async (url) => {
      switch (url) {
        case '/api/setup/status':
          return jsonResponse({ initialized: true });
        case '/api/me':
          return jsonResponse({
            id: adminUser.id,
            username: adminUser.username,
            role: adminUser.role,
            quota: { limit: 20, used: 2, remaining: 18 },
            llm: sampleSlots.chat,
            hasChatModel: true,
          });
        case '/api/materials':
        case '/api/uploads/active':
          return jsonResponse([]);
        case '/api/admin/users?page=1&size=20':
          return jsonResponse({ items: [adminUser], total: 1, page: 1, size: 20 });
        case '/api/admin/users/1/password':
          return new Promise<Response>((resolve) => { resolveReset = resolve; });
        case '/api/auth/preview-token':
          return jsonResponse({ error: '未登录或登录已过期' }, 401);
        default:
          throw new Error(`未模拟的请求：${String(url)}`);
      }
    });

    render(<App />);
    const toggle = await screen.findByRole('button', { name: '管理后台' }, { timeout: 5000 });
    fireEvent.click(toggle);
    fireEvent.click(await screen.findByRole('button', { name: '重置密码' }));
    fireEvent.change(screen.getByLabelText('新密码'), { target: { value: 'fixture-password' } });
    fireEvent.click(screen.getByRole('button', { name: '确认重置' }));
    expect(fetchMock).toHaveBeenCalledWith('/api/admin/users/1/password', expect.objectContaining({
      method: 'POST',
      headers: new Headers({ Authorization: 'Bearer previous-session', 'Content-Type': 'application/json' }),
    }));

    await expect(refreshPreviewToken()).rejects.toMatchObject({ status: 401 });
    expect(localStorage.getItem('sujistudy.token')).toBe('previous-session');

    await act(async () => {
      resolveReset(jsonResponse({ selfSessionRefreshed: true, token: 'fresh-session', previewToken: 'fresh-preview' }));
    });

    expect(await screen.findByText('已重置「root-admin」的登录密码，当前窗口已更新登录凭证，此前的历史登录会话已全部作废。')).toBeVisible();
    expect(toggle).toHaveAttribute('aria-pressed', 'true');
    expect(localStorage.getItem('sujistudy.token')).toBe('fresh-session');
    expect(getPreviewToken()).toBe('fresh-preview');
    await waitFor(() => expect(fetchMock).toHaveBeenCalledWith('/api/me', expect.objectContaining({
      headers: new Headers({ Authorization: 'Bearer fresh-session' }),
    })));
  });

  it('系统设置与平台四槽位模型支持保存规则、测试向量嵌入并回调通知刷新状态', async () => {
    const onSystemChanged = vi.fn();
    const updatedSlots: ModelSlotsConfig = {
      ...sampleSlots,
      embedding: { configured: true, baseUrl: 'https://embed.example/v1', model: 'bge-m3', keyMask: 'sk-***888' },
    };

    fetchMock
      // 初次加载用户标签页
      .mockResolvedValueOnce(jsonResponse({ items: [adminUser], total: 1, page: 1, size: 20 }))
      // 切换到系统设置
      .mockResolvedValueOnce(jsonResponse(sampleSettings))
      // 保存系统设置
      .mockResolvedValueOnce(jsonResponse({
        ...sampleSettings,
        registrationMode: 'open',
        defaultDailyQuota: 40,
        emailVerifyEnabled: true,
      }))
      // 测试 embedding 槽位
      .mockResolvedValueOnce(jsonResponse({ ok: true, latencyMs: 16, message: '连接成功（/v1/embeddings，维度 1024）' }))
      // 保存 embedding 槽位
      .mockResolvedValueOnce(jsonResponse(updatedSlots))
      // 恢复 chat 默认（删除系统 chat 模型）
      .mockResolvedValueOnce(new Response(null, { status: 204 }));

    render(<AdminConsole currentUserId={1} onBack={vi.fn()} onSystemChanged={onSystemChanged} />);
    await screen.findByText('root-admin');

    fireEvent.click(screen.getByRole('tab', { name: '系统设置与默认模型' }));
    expect(await screen.findByLabelText('默认每日免费额度')).toHaveValue(20);

    fireEvent.click(screen.getByRole('button', { name: '注册模式' }));
    fireEvent.click(screen.getByRole('option', { name: '开放注册' }));
    fireEvent.change(screen.getByLabelText('默认每日免费额度'), { target: { value: '40' } });
    const emailVerification = screen.getByRole('checkbox', { name: '启用注册邮箱验证码' });
    expect(emailVerification).not.toBeChecked();
    fireEvent.click(emailVerification);
    fireEvent.click(screen.getByRole('button', { name: '保存系统设置' }));

    expect(await screen.findByText('已保存系统设置。')).toBeVisible();
    expect(fetchMock).toHaveBeenNthCalledWith(3, '/api/admin/settings', expect.objectContaining({
      method: 'PUT',
      body: JSON.stringify({
        deployMode: 'cloud',
        registrationMode: 'open',
        allowedEmailDomains: ['jlu.edu.cn'],
        defaultDailyQuota: 40,
        emailVerifyEnabled: true,
      }),
    }));
    expect(onSystemChanged).toHaveBeenCalledTimes(1);
    expect(emailVerification).toBeChecked();

    // 切到向量嵌入槽位并测试 + 保存
    fireEvent.click(screen.getByRole('tab', { name: /向量嵌入/ }));
    fireEvent.change(screen.getByLabelText('模型地址'), { target: { value: 'https://embed.example/v1' } });
    fireEvent.change(screen.getByLabelText('模型名称'), { target: { value: 'bge-m3' } });
    fireEvent.change(screen.getByLabelText('API Key'), { target: { value: 'sk-embed-dummy' } });

    fireEvent.click(screen.getByRole('button', { name: '测试连接' }));
    expect(await screen.findByText(/维度 1024/)).toBeVisible();
    expect(fetchMock).toHaveBeenNthCalledWith(4, '/api/admin/models/embedding/test', expect.objectContaining({
      method: 'POST',
    }));

    fireEvent.click(screen.getByRole('button', { name: '保存配置' }));
    expect(await screen.findByText('已保存平台默认模型配置。')).toBeVisible();
    expect(fetchMock).toHaveBeenNthCalledWith(5, '/api/admin/models/embedding', expect.objectContaining({
      method: 'PUT',
    }));
    expect(onSystemChanged).toHaveBeenCalledTimes(2);
    expect(screen.getByRole('tab', { name: /向量嵌入/ })).toHaveTextContent('已配置');

    // 切回文本对话并恢复默认（清除平台共享模型）
    fireEvent.click(screen.getByRole('tab', { name: /文本对话/ }));
    fireEvent.click(screen.getByRole('button', { name: '恢复默认' }));
    expect(await screen.findByText('已清除平台默认模型配置。')).toBeVisible();
    expect(fetchMock).toHaveBeenNthCalledWith(6, '/api/admin/models/chat', expect.objectContaining({
      method: 'DELETE',
    }));
    expect(onSystemChanged).toHaveBeenCalledTimes(3);
    expect(screen.getByRole('tab', { name: /文本对话/ })).toHaveTextContent('未配置');
  });

  it('确认后强制下线指定用户，失败可重试', async () => {
    fetchMock
      .mockResolvedValueOnce(jsonResponse({ items: [adminUser, studentUser], total: 2, page: 1, size: 20 }))
      .mockResolvedValueOnce(jsonResponse({ error: '强制下线失败，请重试。' }, 500))
      .mockResolvedValueOnce(new Response(null, { status: 204 }));

    render(<AdminConsole currentUserId={1} onBack={vi.fn()} />);
    const row = (await screen.findByText('alice')).closest('tr')!;
    const forceLogout = within(row).getByRole('button', { name: '强制下线' });
    fireEvent.click(forceLogout);
    fireEvent.click(screen.getByRole('button', { name: '取消' }));
    expect(fetchMock).toHaveBeenCalledTimes(1);

    fireEvent.click(forceLogout);
    const confirmation = screen.getByRole('region', { name: '强制下线：alice' });
    expect(confirmation).toHaveTextContent('该账号在所有设备上的登录会话将失效。');
    const confirm = within(confirmation).getByRole('button', { name: '确认强制下线' });
    fireEvent.click(confirm);
    expect(confirm).toBeDisabled();
    expect(await screen.findByRole('alert')).toHaveTextContent('强制下线失败，请重试。');
    fireEvent.click(confirm);
    expect(await screen.findByRole('status')).toHaveTextContent('已将「alice」强制下线。');
    expect(fetchMock).toHaveBeenNthCalledWith(3, '/api/admin/users/2/revoke-tokens',
      expect.objectContaining({ method: 'POST' }));
  });

  it('按动作和日期筛选操作审计，支持分页和重试', async () => {
    const entry = {
      id: 10,
      actorId: 1,
      actorUsername: 'root-admin',
      action: 'USER_TOKENS_REVOKED',
      targetType: 'USER',
      targetId: '2',
      summary: '已撤销现有会话',
      clientIp: '192.0.2.1',
      createdAt: '2026-12-01T11:00:00',
    };
    fetchMock
      .mockResolvedValueOnce(jsonResponse({ items: [adminUser], total: 1, page: 1, size: 20 }))
      .mockResolvedValueOnce(jsonResponse({ items: [entry], total: 21, page: 1, size: 20 }))
      .mockResolvedValueOnce(jsonResponse({ error: '读取审计日志失败。' }, 500))
      .mockResolvedValueOnce(jsonResponse({ items: [entry], total: 21, page: 2, size: 20 }))
      .mockResolvedValueOnce(jsonResponse({ items: [], total: 0, page: 1, size: 20 }));

    render(<AdminConsole currentUserId={1} onBack={vi.fn()} />);
    await screen.findByText('root-admin');
    expect(fetchMock).toHaveBeenCalledTimes(1);
    fireEvent.keyDown(screen.getByRole('tab', { name: '用户与额度管理' }), { key: 'End' });
    expect(screen.getByRole('tab', { name: '操作审计', selected: true })).toHaveFocus();
    expect(screen.getByRole('status')).toHaveTextContent('正在加载操作审计');
    const table = await screen.findByRole('table', { name: '管理员操作记录' });
    expect(table).toHaveTextContent('强制下线');
    expect(table).toHaveTextContent('用户 · 2');
    expect(table).toHaveTextContent('已撤销现有会话');
    expect(fetchMock).toHaveBeenNthCalledWith(2, '/api/admin/audit-logs?action=&page=1&size=20',
      expect.anything());

    fireEvent.click(screen.getByRole('button', { name: '下一页' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('读取审计日志失败。');
    fireEvent.click(screen.getByRole('button', { name: '重试加载' }));
    expect(await screen.findByText('共 21 条记录 · 第 2 ／ 2 页')).toBeVisible();
    expect(fetchMock).toHaveBeenNthCalledWith(4, '/api/admin/audit-logs?action=&page=2&size=20',
      expect.anything());

    fireEvent.click(screen.getByRole('button', { name: '动作类型' }));
    fireEvent.click(screen.getByRole('option', { name: '强制下线' }));
    fireEvent.change(screen.getByLabelText('开始日期'), { target: { value: '2026-12-01' } });
    fireEvent.change(screen.getByLabelText('结束日期'), { target: { value: '2026-12-02' } });
    fireEvent.click(screen.getByRole('button', { name: '筛选' }));
    expect(await screen.findByText('没有匹配的操作记录。')).toBeVisible();
    expect(fetchMock).toHaveBeenNthCalledWith(5,
      '/api/admin/audit-logs?action=USER_TOKENS_REVOKED&from=2026-12-01&to=2026-12-02&page=1&size=20',
      expect.anything());
  });

  it('系统设置加载失败时只请求一次并停留报错态，点击手动重试可恢复加载', async () => {
    fetchMock
      .mockResolvedValueOnce(jsonResponse({ items: [adminUser], total: 1, page: 1, size: 20 }))
      .mockResolvedValueOnce(jsonResponse({ error: '读取系统设置失败' }, 500))
      .mockResolvedValueOnce(jsonResponse(sampleSettings));

    render(<AdminConsole currentUserId={1} onBack={vi.fn()} />);
    await screen.findByText('root-admin');

    fireEvent.click(screen.getByRole('tab', { name: '系统设置与默认模型' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('读取系统设置失败');

    // 等待一个微任务周期确认不会死循环重试
    await waitFor(() => {
      const settingsCalls = fetchMock.mock.calls.filter(([url]) => url === '/api/admin/settings');
      expect(settingsCalls).toHaveLength(1);
    });

    fireEvent.click(screen.getByRole('button', { name: '重试加载' }));
    expect(await screen.findByLabelText('默认每日免费额度')).toHaveValue(20);
    const settingsCallsAfterRetry = fetchMock.mock.calls.filter(([url]) => url === '/api/admin/settings');
    expect(settingsCallsAfterRetry).toHaveLength(2);
  });
});
