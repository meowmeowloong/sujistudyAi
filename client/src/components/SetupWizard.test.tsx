import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { getToken, setToken } from '../api';
import type { DesktopStatus, FfmpegStatus } from '../api';
import App from '../App';
import SetupWizard from './SetupWizard';

const fetchMock = vi.fn<typeof fetch>();

function jsonResponse(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

function ffmpegStatus(overrides: Partial<FfmpegStatus> = {}): FfmpegStatus {
  return {
    available: false,
    installing: false,
    downloadConfigured: true,
    progressPercent: 0,
    downloadProgressPercent: 0,
    phase: 'IDLE',
    lastError: null,
    ffmpeg: { available: false, source: 'missing', path: null, version: null },
    ffprobe: { available: false, source: 'missing', path: null, version: null },
    ...overrides,
  };
}

function desktopStatus(overrides: Partial<DesktopStatus> = {}): DesktopStatus {
  return {
    deployMode: 'desktop',
    dataDir: 'C:\\Users\\34321\\SujiStudyAI',
    onboardingCompleted: false,
    usingTrialGateway: false,
    trialGatewayConfigured: true,
    trialGatewayUrl: 'https://trial.example',
    trialRemainingUnits: 0,
    trialLimitUnits: 10,
    machineCodeHash: 'a'.repeat(64),
    modelsConfigured: false,
    ffmpeg: ffmpegStatus(),
    ...overrides,
  };
}

const desktopSetupStatus = {
  initialized: false,
  deployMode: 'desktop' as const,
  registrationMode: 'open' as const,
  allowedEmailDomains: [],
  defaultDailyQuota: 20,
};

beforeEach(() => {
  fetchMock.mockReset();
  localStorage.clear();
  fetchMock.mockImplementation(async () => jsonResponse({}, 404));
  // 介绍页底栏会取一次 GitHub 星数，这里固定返回零值，不占用测试为后端准备的 once 队列。
  vi.stubGlobal('fetch', vi.fn((input: RequestInfo | URL, init?: RequestInit) => {
    if (String(input).startsWith('https://api.github.com/')) {
      return Promise.resolve(jsonResponse({ stargazers_count: 0 }));
    }
    return fetchMock(input, init);
  }));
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

  it('遇到 409 已初始化冲突时提示错误，前往登录时重新检查部署模式', async () => {
    const initialStatus = {
      initialized: false,
      deployMode: 'local',
      registrationMode: 'open',
      allowedEmailDomains: [],
      defaultDailyQuota: 20,
    };
    fetchMock
      .mockResolvedValueOnce(jsonResponse(initialStatus))
      .mockResolvedValueOnce(jsonResponse({ error: '系统已完成初始化' }, 409))
      .mockResolvedValueOnce(jsonResponse({
        ...initialStatus,
        initialized: true,
        deployMode: 'cloud',
        registrationMode: 'jlu-email',
        allowedEmailDomains: ['jlu.edu.cn'],
      }));

    render(<App />);
    expect(await screen.findByRole('heading', { name: '欢迎使用速吉学习' })).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: '下一步' }));
    fireEvent.change(screen.getByLabelText('管理员用户名'), { target: { value: 'admin' } });
    fireEvent.change(screen.getByLabelText('管理员密码（至少 8 位）'), { target: { value: 'password-123' } });
    fireEvent.change(screen.getByLabelText('确认管理员密码'), { target: { value: 'password-123' } });
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));
    fireEvent.click(screen.getByRole('button', { name: '跳过并完成初始化' }));

    expect(await screen.findByRole('alert')).toHaveTextContent('系统已完成初始化');
    fireEvent.click(screen.getByRole('button', { name: '前往登录' }));

    expect(await screen.findByRole('heading', { name: '把一学期的材料变成能追问的笔记' })).toBeVisible();
    // 重新检查后为云端版，介绍页提示本地版具备学在吉大导入能力。
    expect(screen.getByRole('heading', { name: '本地版可从学在吉大导入' })).toBeVisible();
    expect(fetchMock.mock.calls.map(([url]) => url)).toEqual([
      '/api/setup/status', '/api/setup/initialize', '/api/setup/status',
    ]);
  });
});

describe('App 初始化分流与禁用态处理', () => {
  it('未初始化时进入向导，完成后进入工作区并采用初始化后的部署模式', async () => {
    fetchMock.mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/api/setup/status') {
        return jsonResponse({
          initialized: false,
          deployMode: 'cloud',
          registrationMode: 'jlu-email',
          allowedEmailDomains: ['jlu.edu.cn'],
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

    fireEvent.click(screen.getByRole('radio', { name: /本地个人版/ }));
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));
    fireEvent.change(screen.getByLabelText('管理员用户名'), { target: { value: 'admin' } });
    fireEvent.change(screen.getByLabelText('管理员密码（至少 8 位）'), { target: { value: 'admin-pass-123' } });
    fireEvent.change(screen.getByLabelText('确认管理员密码'), { target: { value: 'admin-pass-123' } });
    fireEvent.click(screen.getByRole('button', { name: '下一步' }));
    fireEvent.click(screen.getByRole('button', { name: '跳过并完成初始化' }));

    expect(await screen.findByRole('heading', { name: '材料库' }, { timeout: 5000 })).toBeVisible();
    expect(screen.getByText(/尚未配置文本对话模型/)).toBeVisible();

    act(() => setToken(null));
    expect(screen.queryByText(/学在吉大/)).not.toBeInTheDocument();
  });

  it('系统状态为已初始化的云端版时，介绍页展示学在吉大导入说明', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({
      initialized: true,
      deployMode: 'cloud',
      registrationMode: 'jlu-email',
      allowedEmailDomains: ['jlu.edu.cn'],
      defaultDailyQuota: 20,
    }));

    render(<App />);

    expect(await screen.findByRole('heading', { name: '把一学期的材料变成能追问的笔记' })).toBeVisible();
    expect(screen.getByRole('heading', { name: '本地版可从学在吉大导入' })).toBeVisible();
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('检查系统状态失败时展示介绍页，访客可进入登录', async () => {
    fetchMock.mockRejectedValueOnce(new Error('network down'));
    fetchMock.mockResolvedValueOnce(jsonResponse({
      deployMode: 'local',
      registrationMode: 'open',
      allowedEmailDomains: [],
      accountManagementEnabled: true,
    }));

    render(<App />);
    expect(await screen.findByRole('heading', { name: '把一学期的材料变成能追问的笔记' })).toBeVisible();
    expect(screen.queryByRole('heading', { name: '欢迎使用速吉学习' })).toBeNull();
    expect(screen.queryByLabelText('账户')).toBeNull();
    expect(fetchMock).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole('button', { name: '登录' }));
    expect(await screen.findByRole('dialog', { name: '登录' })).toBeVisible();
    expect(screen.getByRole('heading', { name: '登录' })).toBeVisible();
    expect(screen.getByLabelText('账户')).toHaveFocus();
    expect(await screen.findByRole('button', { name: '注册账户' })).toBeVisible();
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
      if (url === '/api/auth/login') {
        return jsonResponse({ error: '账户或密码错误' }, 401);
      }
      return jsonResponse({}, 404);
    });

    render(<App />);
    expect(await screen.findByRole('heading', { name: '登录' })).toBeVisible();
    expect(screen.getByRole('alert')).toHaveTextContent('账户已被禁用，请联系管理员');
    expect(getToken()).toBeNull();

    const dialog = screen.getByRole('dialog', { name: '登录' });
    fireEvent.change(screen.getByLabelText('账户'), { target: { value: 'student' } });
    fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'fixture-password' } });
    // 介绍页顶部与弹窗里都有「登录」按钮，提交时限定在弹窗内取值。
    fireEvent.click(within(dialog).getByRole('button', { name: '登录' }));

    expect(await screen.findByRole('alert')).toHaveTextContent('账户或密码错误');
    expect(screen.getByRole('dialog', { name: '登录' })).toBeVisible();
    expect(screen.getByRole('heading', { level: 2, name: '登录' })).toBeVisible();
  });
});

describe('SetupWizard 桌面端三步启程向导', () => {
  it('静默建立本机会话，领取免配置免费体验，完成 FFmpeg 体检安装并回调进入工作区', async () => {
    const onCompleted = vi.fn();
    const readyFfmpeg = ffmpegStatus({
      available: true,
      phase: 'DONE',
      progressPercent: 100,
      downloadProgressPercent: 100,
      ffmpeg: {
        available: true, source: 'private-bin',
        path: 'C:\\Users\\34321\\SujiStudyAI\\bin\\ffmpeg.exe', version: 'ffmpeg version 7.0',
      },
      ffprobe: {
        available: true, source: 'private-bin',
        path: 'C:\\Users\\34321\\SujiStudyAI\\bin\\ffprobe.exe', version: 'ffprobe version 7.0',
      },
    });
    fetchMock.mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/api/desktop/status') return jsonResponse(desktopStatus());
      if (url === '/api/desktop/session') {
        return jsonResponse({
          token: 'desktop-session-token',
          previewToken: 'desktop-preview-token',
          user: { id: 1, username: 'desktop', role: 'ADMIN' },
          onboardingCompleted: false,
        });
      }
      if (url === '/api/desktop/trial/claim') {
        return jsonResponse({
          claimed: true,
          remainingUnits: 9,
          limitUnits: 10,
          expiresAt: '2027-01-01T00:00:00Z',
          guides: [],
          usingTrialGateway: true,
          modelsConfigured: true,
          onboardingCompleted: false,
          status: desktopStatus({
            usingTrialGateway: true,
            modelsConfigured: true,
            trialRemainingUnits: 9,
            trialLimitUnits: 10,
          }),
        });
      }
      if (url === '/api/desktop/ffmpeg/status') return jsonResponse(ffmpegStatus());
      if (url === '/api/desktop/ffmpeg/install') return jsonResponse(readyFfmpeg);
      if (url === '/api/desktop/complete') {
        return jsonResponse(desktopStatus({
          onboardingCompleted: true,
          usingTrialGateway: true,
          modelsConfigured: true,
          trialRemainingUnits: 9,
          trialLimitUnits: 10,
          ffmpeg: readyFfmpeg,
        }));
      }
      return jsonResponse({}, 404);
    });

    render(<SetupWizard initialStatus={desktopSetupStatus} onCompleted={onCompleted} />);

    expect(await screen.findByText('C:\\Users\\34321\\SujiStudyAI')).toBeVisible();
    expect(screen.getByText('免登录单机使用，数据全部留在您的电脑上')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: '开始配置' }));
    await waitFor(() => expect(getToken()).toBe('desktop-session-token'));
    expect(fetchMock).toHaveBeenCalledWith('/api/desktop/session', expect.objectContaining({ method: 'POST' }));

    expect(await screen.findByRole('button', { name: '一键领取并配置体验额度' })).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '一键领取并配置体验额度' }));
    expect(await screen.findByText(/体验额度已领取：剩余 9 ／ 总计 10/)).toBeVisible();
    expect(screen.getByText(/4 个模型槽位已就绪/)).toBeVisible();
    expect(fetchMock).toHaveBeenCalledWith('/api/desktop/trial/claim', expect.objectContaining({ method: 'POST' }));

    fireEvent.click(screen.getByRole('button', { name: '下一步' }));
    expect(await screen.findByText('FFmpeg 未就绪')).toBeVisible();
    expect(screen.getByRole('button', { name: '重新检测' })).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: '一键安装 FFmpeg' }));
    await waitFor(() => expect(fetchMock)
      .toHaveBeenCalledWith('/api/desktop/ffmpeg/install', expect.objectContaining({ method: 'POST' })));
    expect(await screen.findByText('FFmpeg 已就绪')).toBeVisible();
    expect(screen.getByText('ffprobe 已就绪')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: '完成并进入工作区' }));
    await waitFor(() => expect(onCompleted).toHaveBeenCalledOnce());
    expect(onCompleted).toHaveBeenCalledWith(expect.objectContaining({
      deployMode: 'desktop',
      onboardingCompleted: true,
    }));
    expect(fetchMock).toHaveBeenCalledWith('/api/desktop/complete', expect.objectContaining({ method: 'POST' }));
  });

  it('展示网关不可用中文引导，支持预设胶囊与个人 API Key 一键填充四槽位并跳过进入体检', async () => {
    const onCompleted = vi.fn();
    const readyFfmpeg = ffmpegStatus({
      available: true,
      phase: 'DONE',
      ffmpeg: { available: true, source: 'private-bin', path: '/bin/ffmpeg', version: 'ffmpeg 7.0' },
      ffprobe: { available: true, source: 'private-bin', path: '/bin/ffprobe', version: 'ffprobe 7.0' },
    });
    fetchMock.mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/api/desktop/status') {
        return jsonResponse(desktopStatus({
          dataDir: 'D:\\SujiStudy',
          trialGatewayConfigured: false,
          trialGatewayUrl: null,
        }));
      }
      if (url === '/api/desktop/session') {
        return jsonResponse({
          token: 'desktop-session-token',
          user: { id: 1, username: 'desktop', role: 'ADMIN' },
          onboardingCompleted: false,
        });
      }
      if (url === '/api/desktop/models/apply-key') {
        return jsonResponse(desktopStatus({ modelsConfigured: true }));
      }
      if (url === '/api/desktop/ffmpeg/status') return jsonResponse(readyFfmpeg);
      return jsonResponse({}, 404);
    });

    render(<SetupWizard initialStatus={desktopSetupStatus} onCompleted={onCompleted} />);
    fireEvent.click(await screen.findByRole('button', { name: '开始配置' }));
    await waitFor(() => expect(getToken()).toBe('desktop-session-token'));

    expect(await screen.findByText(/公益体验网关暂不可用/)).toBeVisible();
    expect(screen.getByRole('button', { name: '免配置免费体验' })).toHaveAttribute('aria-pressed', 'true');
    fireEvent.click(screen.getByRole('button', { name: /使用我的 API Key/ }));

    expect(screen.getByRole('button', { name: '硅基流动（SiliconFlow）' })).toHaveAttribute('aria-pressed', 'true');
    expect(screen.getByRole('button', { name: '智谱 AI（BigModel）' })).toBeVisible();
    expect(screen.getByRole('button', { name: '阿里云百炼' })).toBeVisible();
    const keyLink = screen.getByRole('link', { name: '前往官网获取免费 Key' });
    expect(keyLink).toHaveAttribute('href', 'https://cloud.siliconflow.cn/i/HJEAkClz');
    expect(keyLink).toHaveAttribute('target', '_blank');
    expect(keyLink).toHaveAttribute('rel', 'noreferrer');

    fireEvent.click(screen.getByRole('button', { name: '智谱 AI（BigModel）' }));
    expect(screen.getByRole('link', { name: '前往官网获取免费 Key' }))
      .toHaveAttribute('href', 'https://www.bigmodel.cn/invite?icode=aMyt%2BDprP9b1VdaQmZMFfJmwcr074zMJTpgMb8zZZvg%3D');
    fireEvent.click(screen.getByRole('button', { name: '硅基流动（SiliconFlow）' }));

    fireEvent.change(screen.getByLabelText('API Key'), { target: { value: ' sk-desktop-test ' } });
    fireEvent.click(screen.getByRole('button', { name: '一键应用全部可用槽位' }));
    expect(await screen.findByText(/已将 硅基流动（SiliconFlow） 应用到全部可用模型槽位/)).toBeVisible();

    const applyCall = fetchMock.mock.calls.find(([url]) => url === '/api/desktop/models/apply-key');
    expect(applyCall?.[1]?.method).toBe('POST');
    expect(JSON.parse(String(applyCall?.[1]?.body))).toEqual({
      baseUrl: 'https://api.siliconflow.cn/v1',
      apiKey: 'sk-desktop-test',
      models: {
        chat: 'Qwen/Qwen2.5-72B-Instruct',
        asr: 'XingChenAGI/XingChenASR-Diarize-V3.0',
        ocr: 'Qwen/Qwen2.5-VL-72B-Instruct',
        embedding: 'BAAI/bge-m3',
      },
    });

    fireEvent.click(screen.getByRole('button', { name: '先跳过，稍后再配' }));
    expect(await screen.findByText('FFmpeg 已就绪')).toBeVisible();
    expect(screen.getByText(/4 个模型槽位已就绪/)).toBeVisible();
    expect(onCompleted).not.toHaveBeenCalled();
  });
});
