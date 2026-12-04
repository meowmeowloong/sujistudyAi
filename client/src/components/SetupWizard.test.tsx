import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { getToken, setToken } from '../api';
import App from '../App';
import SetupWizard from './SetupWizard';

const fetchMock = vi.fn<typeof fetch>();

function jsonResponse(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

beforeEach(() => {
  fetchMock.mockReset();
  localStorage.clear();
  vi.stubGlobal('fetch', fetchMock);
});

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('SetupWizard 初始化向导', () => {
  it('本地个人版三步向导支持跳过模型配置并写入 token', async () => {
    const onCompleted = vi.fn();
    let resolveSubmit!: (response: Response) => void;
    fetchMock.mockImplementationOnce(() => new Promise((resolve) => { resolveSubmit = resolve; }));

    render(<SetupWizard onCompleted={onCompleted} />);

    // 第 1 步：默认选中本地个人版
    expect(screen.getByRole('radio', { name: /本地个人版/ })).toBeChecked();
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));

    // 第 2 步：校验密码长度与一致性
    fireEvent.change(screen.getByLabelText('管理员用户名'), { target: { value: 'local-admin' } });
    fireEvent.change(screen.getByLabelText('管理员密码（至少 8 位）'), { target: { value: 'short' } });
    fireEvent.change(screen.getByLabelText('确认管理员密码'), { target: { value: 'short' } });
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));
    expect(screen.getByRole('alert')).toHaveTextContent('管理员密码至少需要 8 位');

    fireEvent.change(screen.getByLabelText('管理员密码（至少 8 位）'), { target: { value: 'strong-pass-123' } });
    fireEvent.change(screen.getByLabelText('确认管理员密码'), { target: { value: 'mismatch-pass' } });
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));
    expect(screen.getByRole('alert')).toHaveTextContent('两次输入的密码不一致');

    fireEvent.change(screen.getByLabelText('确认管理员密码'), { target: { value: 'strong-pass-123' } });
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));

    // 第 3 步：本地版四槽位与跳过
    expect(screen.getByRole('tab', { name: /文本对话/ })).toBeVisible();
    expect(screen.getByRole('tab', { name: /向量嵌入/ })).toBeVisible();
    expect(screen.queryByRole('checkbox', { name: '启用注册邮箱验证码' })).not.toBeInTheDocument();
    const skipBtn = screen.getByRole('button', { name: '跳过并完成初始化' });
    fireEvent.click(skipBtn);

    // 提交期间防连点
    expect(skipBtn).toBeDisabled();
    const loadingButtons = screen.getAllByRole('button', { name: '正在初始化…' });
    expect(loadingButtons).toHaveLength(2);
    loadingButtons.forEach((button) => expect(button).toBeDisabled());
    expect(fetchMock).toHaveBeenCalledTimes(1);

    const [requestUrl, requestInit] = fetchMock.mock.calls[0];
    expect(requestUrl).toBe('/api/setup/initialize');
    expect(requestInit?.method).toBe('POST');
    expect(JSON.parse(String(requestInit?.body))).toEqual({
      deployMode: 'local',
      adminUsername: 'local-admin',
      adminPassword: 'strong-pass-123',
    });

    const resultPayload = {
      token: 'wizard-jwt-token',
      user: { id: 1, username: 'local-admin', role: 'ADMIN' },
      config: {
        deployMode: 'local',
        registrationMode: 'open',
        allowedEmailDomains: [],
        accountManagementEnabled: true,
        initialized: true,
        defaultDailyQuota: 20,
      },
    };
    await act(async () => resolveSubmit(jsonResponse(resultPayload)));

    expect(getToken()).toBe('wizard-jwt-token');
    expect(onCompleted).toHaveBeenCalledWith(resultPayload);
  });

  it('云端多用户版校验邮箱并提交注册策略、域名白名单、默认额度与共享模型', async () => {
    const onCompleted = vi.fn();
    fetchMock.mockResolvedValueOnce(jsonResponse({
      token: 'cloud-admin-token',
      user: { id: 1, username: 'cloud-admin', role: 'ADMIN' },
      config: {
        deployMode: 'cloud',
        registrationMode: 'jlu-email',
        allowedEmailDomains: ['jlu.edu.cn', 'mails.jlu.edu.cn'],
        accountManagementEnabled: true,
        initialized: true,
        defaultDailyQuota: 35,
        emailVerifyEnabled: true,
      },
    }));

    render(<SetupWizard onCompleted={onCompleted} />);

    fireEvent.click(screen.getByRole('radio', { name: /云端多用户版/ }));
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));

    fireEvent.change(screen.getByLabelText('管理员用户名'), { target: { value: 'cloud-admin' } });
    fireEvent.change(screen.getByLabelText('管理员密码（至少 8 位）'), { target: { value: 'cloud-pass-888' } });
    fireEvent.change(screen.getByLabelText('确认管理员密码'), { target: { value: 'cloud-pass-888' } });
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));
    expect(screen.getByRole('alert')).toHaveTextContent('云端多用户版必须填写有效的管理员邮箱');

    fireEvent.change(screen.getByLabelText('管理员邮箱（必填）'), { target: { value: 'admin@jlu.edu.cn' } });
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));

    fireEvent.change(screen.getByLabelText('注册策略'), { target: { value: 'jlu-email' } });
    fireEvent.change(screen.getByLabelText('允许邮箱域名（英文逗号分隔）'), {
      target: { value: 'jlu.edu.cn, mails.jlu.edu.cn' },
    });
    fireEvent.change(screen.getByLabelText('默认每日免费额度'), { target: { value: '35' } });
    const emailVerification = screen.getByRole('checkbox', { name: '启用注册邮箱验证码' });
    expect(emailVerification).not.toBeChecked();
    fireEvent.click(emailVerification);

    // 展开可选平台共享默认模型并填写向量嵌入槽位
    fireEvent.click(screen.getByText(/可选：配置平台共享默认模型/));
    fireEvent.click(screen.getByRole('tab', { name: /向量嵌入/ }));
    fireEvent.change(screen.getByLabelText('向量嵌入 · 模型地址'), { target: { value: 'https://embed.example/v1' } });
    fireEvent.change(screen.getByLabelText('向量嵌入 · 模型名称'), { target: { value: 'bge-m3' } });
    fireEvent.change(screen.getByLabelText('向量嵌入 · API Key'), { target: { value: 'sk-dummy-value' } });

    fireEvent.click(screen.getByRole('button', { name: '完成初始化' }));

    await waitFor(() => expect(onCompleted).toHaveBeenCalledOnce());
    const body = JSON.parse(String(fetchMock.mock.calls[0][1]?.body));
    expect(body).toEqual({
      deployMode: 'cloud',
      adminUsername: 'cloud-admin',
      adminEmail: 'admin@jlu.edu.cn',
      adminPassword: 'cloud-pass-888',
      registrationMode: 'jlu-email',
      allowedEmailDomains: ['jlu.edu.cn', 'mails.jlu.edu.cn'],
      defaultDailyQuota: 35,
      emailVerifyEnabled: true,
      models: {
        embedding: {
          baseUrl: 'https://embed.example/v1',
          model: 'bge-m3',
          apiKey: 'sk-dummy-value',
        },
      },
    });
  });

  it('遇到 409 已初始化冲突时提示错误并允许跳转登录', async () => {
    const onAlreadyInitialized = vi.fn();
    fetchMock.mockResolvedValueOnce(jsonResponse({ error: '系统已完成初始化' }, 409));

    render(<SetupWizard onCompleted={vi.fn()} onAlreadyInitialized={onAlreadyInitialized} />);
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));
    fireEvent.change(screen.getByLabelText('管理员用户名'), { target: { value: 'admin' } });
    fireEvent.change(screen.getByLabelText('管理员密码（至少 8 位）'), { target: { value: 'password-123' } });
    fireEvent.change(screen.getByLabelText('确认管理员密码'), { target: { value: 'password-123' } });
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));
    fireEvent.click(screen.getByRole('button', { name: '跳过并完成初始化' }));

    expect(await screen.findByRole('alert')).toHaveTextContent('系统已完成初始化');
    fireEvent.click(screen.getByRole('button', { name: '前往登录' }));
    expect(onAlreadyInitialized).toHaveBeenCalledOnce();
  });
});

describe('App 初始化分流与禁用态处理', () => {
  it('当 /api/setup/status 返回 initialized=false 时进入向导，完成后进入工作区', async () => {
    fetchMock.mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/api/setup/status') {
        return jsonResponse({
          initialized: false,
          deployMode: 'local',
          registrationMode: 'open',
          allowedEmailDomains: [],
          defaultDailyQuota: 20,
        });
      }
      if (url === '/api/setup/initialize') {
        return jsonResponse({
          token: 'setup-done-token',
          user: { id: 1, username: 'admin', role: 'ADMIN' },
          config: {
            deployMode: 'local',
            registrationMode: 'open',
            allowedEmailDomains: [],
            accountManagementEnabled: true,
            initialized: true,
            defaultDailyQuota: 20,
          },
        });
      }
      if (url === '/api/me') {
        return jsonResponse({
          id: 1,
          username: 'admin',
          role: 'ADMIN',
          quota: { limit: 0, used: 0, remaining: 0, unlimited: true },
          llm: { configured: false, baseUrl: null, model: null, keyMask: null },
          hasChatModel: false,
        });
      }
      if (url === '/api/materials') return jsonResponse([]);
      return jsonResponse({}, 404);
    });

    render(<App />);
    expect(await screen.findByRole('heading', { name: '欢迎使用速吉学习' })).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: '下一步' }));
    fireEvent.change(screen.getByLabelText('管理员用户名'), { target: { value: 'admin' } });
    fireEvent.change(screen.getByLabelText('管理员密码（至少 8 位）'), { target: { value: 'admin-pass-123' } });
    fireEvent.change(screen.getByLabelText('确认管理员密码'), { target: { value: 'admin-pass-123' } });
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));
    fireEvent.click(screen.getByRole('button', { name: '跳过并完成初始化' }));

    expect(await screen.findByRole('heading', { name: '材料库' }, { timeout: 5000 })).toBeVisible();
    expect(screen.getByText(/尚未配置文本对话模型/)).toBeVisible();
  });

  it('当 /api/setup/status 失败或返回 initialized=true 时静默回退登录页', async () => {
    fetchMock.mockRejectedValueOnce(new Error('network down'));
    fetchMock.mockResolvedValueOnce(jsonResponse({
      deployMode: 'cloud',
      registrationMode: 'off',
      allowedEmailDomains: [],
      accountManagementEnabled: true,
    }));

    render(<App />);
    expect(await screen.findByRole('heading', { name: '登录' })).toBeVisible();
    expect(screen.queryByRole('heading', { name: '欢迎使用速吉学习' })).toBeNull();
  });

  it('已持 token 访问 /api/me 返回 403 ACCOUNT_DISABLED 时清除无效 token 并提示禁用原因', async () => {
    setToken('stale-disabled-token');
    fetchMock.mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/api/setup/status') {
        return jsonResponse({
          initialized: true,
          deployMode: 'cloud',
          registrationMode: 'jlu-email',
          allowedEmailDomains: ['jlu.edu.cn'],
          defaultDailyQuota: 20,
        });
      }
      if (url === '/api/me') {
        return jsonResponse({ error: '账户已被禁用，请联系管理员', code: 'ACCOUNT_DISABLED' }, 403);
      }
      if (url === '/api/auth/config') {
        return jsonResponse({
          deployMode: 'cloud',
          registrationMode: 'jlu-email',
          allowedEmailDomains: ['jlu.edu.cn'],
          accountManagementEnabled: true,
        });
      }
      return jsonResponse({}, 404);
    });

    render(<App />);
    expect(await screen.findByRole('heading', { name: '登录' })).toBeVisible();
    expect(screen.getByRole('alert')).toHaveTextContent('账户已被禁用，请联系管理员');
    expect(getToken()).toBeNull();
  });
});
