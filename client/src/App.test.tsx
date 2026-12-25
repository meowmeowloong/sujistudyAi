import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import App from './App';
import { getToken, setToken } from './api';

const fetchMock = vi.fn<typeof fetch>();

function jsonResponse(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
}

const authConfig = { deployMode: 'local', registrationMode: 'off', allowedEmailDomains: [], accountManagementEnabled: false };

/** 未登录访客进入介绍页。 */
async function renderSignedOut() {
  fetchMock.mockResolvedValueOnce(jsonResponse({ initialized: true, deployMode: 'local' }));
  fetchMock.mockResolvedValueOnce(jsonResponse(authConfig));
  const result = render(<App />);
  await waitFor(() => expect(screen.getByRole('button', { name: '登录' })).toBeInTheDocument());
  return result;
}

/** 已持 token 的访客被停用后，App 带着 notice 直接打开登录弹窗。 */
async function renderSignedOutWithNotice(notice: string) {
  setToken('stale-disabled-token');
  fetchMock.mockImplementation(async (input) => {
    const url = typeof input === 'string' ? input : input.toString();
    if (url === '/api/setup/status') return jsonResponse({ initialized: true, deployMode: 'local' });
    if (url === '/api/me') return jsonResponse({ error: notice, code: 'ACCOUNT_DISABLED' }, 403);
    if (url === '/api/auth/config') return jsonResponse(authConfig);
    return jsonResponse({}, 404);
  });
  const result = render(<App />);
  const dialog = await screen.findByRole('dialog', { name: '登录' });
  return { ...result, dialog };
}

async function openLoginDialog() {
  const result = await renderSignedOut();
  const trigger = screen.getByRole('button', { name: '登录' });
  fireEvent.click(trigger);
  const dialog = await screen.findByRole('dialog', { name: '登录' });
  return { ...result, dialog, trigger };
}

/** 弹窗内的提交按钮与介绍页顶部的「登录」按钮同名，取值限定在弹窗内。 */
function submitInside(dialog: HTMLElement) {
  return within(dialog).getByRole('button', { name: '登录' });
}

beforeEach(() => {
  setToken(null);
  fetchMock.mockReset();
  vi.stubGlobal('fetch', fetchMock);
});

afterEach(() => {
  vi.unstubAllGlobals();
  setToken(null);
});

describe('App 登录弹窗', () => {
  it('介绍页上点击登录，在页面上打开弹窗而不切换到独立登录页', async () => {
    await renderSignedOut();
    expect(screen.queryByRole('dialog')).toBeNull();

    fireEvent.click(screen.getByRole('button', { name: '登录' }));

    const dialog = await screen.findByRole<HTMLDialogElement>('dialog', { name: '登录' });
    expect(dialog).toHaveAttribute('open');
    expect(dialog).toHaveClass('glass');
    expect(screen.getByRole('heading', { level: 1, name: '把一学期的材料变成能追问的笔记' })).toBeVisible();
    expect(screen.queryByRole('heading', { level: 1, name: '把课程材料整理成复习笔记' })).toBeNull();
    expect(document.querySelector('main.sign-in')).toBeNull();
  });

  it('打开后聚焦账户输入，Esc 关闭后焦点回到登录按钮', async () => {
    const { dialog, trigger } = await openLoginDialog();

    expect(document.activeElement).toBe(screen.getByLabelText('账户'));
    fireEvent(dialog, new Event('cancel', { bubbles: true, cancelable: true }));

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(screen.getByRole('heading', { level: 1, name: '把一学期的材料变成能追问的笔记' })).toBeVisible();
    expect(document.activeElement).toBe(trigger);
  });

  it('按下并松开在遮罩上时关闭弹窗，点在弹窗内容上不关闭', async () => {
    const { dialog } = await openLoginDialog();

    fireEvent.mouseDown(dialog, { clientX: 0, clientY: 0 });
    fireEvent.click(dialog, { clientX: 0, clientY: 0 });
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());

    fireEvent.click(screen.getByRole('button', { name: '登录' }));
    const reopened = await screen.findByRole('dialog', { name: '登录' });
    fireEvent.mouseDown(screen.getByLabelText('账户'));
    fireEvent.click(reopened, { clientX: 0, clientY: 0 });
    expect(reopened).toBeInTheDocument();
  });

  it('在弹窗里登录成功后写入 token，弹窗随会话切换关闭', async () => {
    const { dialog } = await openLoginDialog();
    fetchMock.mockResolvedValueOnce(jsonResponse({ token: 'dialog-session', user: { id: 3, username: 'student', role: 'USER' } }));
    fetchMock.mockResolvedValueOnce(jsonResponse({
      id: 3, username: 'student', role: 'USER',
      quota: { limit: 12, used: 0, remaining: 12 },
      llm: { configured: false, baseUrl: null, model: null, keyMask: null },
    }));

    fireEvent.change(screen.getByLabelText('账户'), { target: { value: 'student' } });
    fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'fixture-password' } });
    await act(async () => fireEvent.click(submitInside(dialog)));

    await waitFor(() => expect(getToken()).toBe('dialog-session'));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(fetchMock).toHaveBeenCalledWith('/api/auth/login', expect.objectContaining({
      method: 'POST',
      body: JSON.stringify({ username: 'student', password: 'fixture-password' }),
    }));
  });

  it('登录失败在弹窗内显示错误提示并保留弹窗', async () => {
    const { dialog } = await openLoginDialog();
    fetchMock.mockResolvedValueOnce(jsonResponse({ error: '账户或密码不正确。' }, 401));

    fireEvent.change(screen.getByLabelText('账户'), { target: { value: 'student' } });
    fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'wrong' } });
    fireEvent.click(submitInside(dialog));

    expect(await screen.findByRole('alert')).toHaveTextContent('账户或密码不正确。');
    expect(screen.getByRole('dialog', { name: '登录' })).toBeInTheDocument();
    expect(getToken()).toBeNull();
  });

  it('账户被停用时直接打开弹窗并显示通知，关闭后清掉通知', async () => {
    const { dialog } = await renderSignedOutWithNotice('账户已停用，请联系管理员。');
    expect(dialog).toBeVisible();
    expect(screen.getByRole('alert')).toHaveTextContent('账户已停用，请联系管理员。');

    fireEvent(dialog, new Event('cancel', { bubbles: true, cancelable: true }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(screen.queryByRole('alert')).toBeNull();
  });
});

describe('App 桌面端免登录与向导', () => {
  const desktopProfile = {
    id: 9,
    username: 'desktop',
    role: 'ADMIN',
    quota: { limit: 0, used: 0, remaining: 0, unlimited: true },
    llm: { configured: true, baseUrl: 'https://api.example.com/v1', model: 'chat-model', keyMask: '***' },
    hasChatModel: true,
  };

  function desktopWorkspaceRoutes(url: string) {
    if (url === '/api/me') return jsonResponse(desktopProfile);
    if (url === '/api/materials') return jsonResponse([]);
    if (url === '/api/uploads/active') return jsonResponse([]);
    if (url === '/api/assistant/sessions') return jsonResponse([]);
    if (url === '/api/ilearn/session') return jsonResponse({ error: '未登录' }, 404);
    return jsonResponse({}, 404);
  }

  it('已初始化桌面端且无 token 时自动建立本机会话并直入工作区，同时隐藏管理后台', async () => {
    let resolveSession!: (response: Response) => void;
    fetchMock.mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/api/setup/status') {
        return jsonResponse({
          initialized: true,
          deployMode: 'desktop',
          registrationMode: 'off',
          allowedEmailDomains: [],
          defaultDailyQuota: 20,
        });
      }
      if (url === '/api/desktop/session') {
        return new Promise<Response>((resolve) => { resolveSession = resolve; });
      }
      return desktopWorkspaceRoutes(url);
    });

    render(<App />);

    const loading = await screen.findByText('正在建立桌面端本机会话…');
    expect(loading).toBeVisible();
    expect(loading.closest('.panel')).toHaveClass('glass');
    expect(screen.queryByRole('heading', { name: '把一学期的材料变成能追问的笔记' })).toBeNull();
    expect(fetchMock).toHaveBeenCalledWith('/api/desktop/session', expect.objectContaining({ method: 'POST' }));

    await act(async () => resolveSession(jsonResponse({
      token: 'desktop-auto-token',
      previewToken: 'desktop-preview-token',
      user: { id: 9, username: 'desktop', role: 'ADMIN' },
      onboardingCompleted: true,
    })));

    expect(await screen.findByRole('heading', { name: '材料库' }, { timeout: 5000 })).toBeVisible();
    expect(getToken()).toBe('desktop-auto-token');
    expect(screen.queryByRole('button', { name: '登录' })).toBeNull();
    expect(screen.queryByRole('button', { name: '管理后台' })).toBeNull();
  });

  it('桌面端自动会话失败时展示错误与重试按钮，重试成功后进入工作区', async () => {
    let sessionCalls = 0;
    fetchMock.mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/api/setup/status') {
        return jsonResponse({
          initialized: true,
          deployMode: 'desktop',
          registrationMode: 'off',
          allowedEmailDomains: [],
          defaultDailyQuota: 20,
        });
      }
      if (url === '/api/desktop/session') {
        sessionCalls += 1;
        if (sessionCalls === 1) return jsonResponse({ error: '本机会话暂时不可用' }, 503);
        return jsonResponse({
          token: 'desktop-retry-token',
          user: { id: 9, username: 'desktop', role: 'ADMIN' },
          onboardingCompleted: true,
        });
      }
      return desktopWorkspaceRoutes(url);
    });

    render(<App />);

    expect(await screen.findByRole('alert')).toHaveTextContent('本机会话暂时不可用');
    fireEvent.click(screen.getByRole('button', { name: '重试' }));

    expect(await screen.findByRole('heading', { name: '材料库' }, { timeout: 5000 })).toBeVisible();
    expect(getToken()).toBe('desktop-retry-token');
    expect(sessionCalls).toBe(2);
  });

  it('未初始化的桌面端直接渲染三步启程向导', async () => {
    fetchMock.mockImplementation(async (input) => {
      const url = typeof input === 'string' ? input : input.toString();
      if (url === '/api/setup/status') {
        return jsonResponse({
          initialized: false,
          deployMode: 'desktop',
          registrationMode: 'off',
          allowedEmailDomains: [],
          defaultDailyQuota: 20,
        });
      }
      if (url === '/api/desktop/status') {
        return jsonResponse({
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
          ffmpeg: {
            available: false,
            installing: false,
            downloadConfigured: true,
            progressPercent: 0,
            downloadProgressPercent: 0,
            phase: 'IDLE',
            lastError: null,
            ffmpeg: { available: false, source: 'missing', path: null, version: null },
            ffprobe: { available: false, source: 'missing', path: null, version: null },
          },
        });
      }
      return jsonResponse({}, 404);
    });

    render(<App />);

    expect(await screen.findByRole('heading', { name: '欢迎使用速吉学习桌面端' })).toBeVisible();
    expect(screen.getByText('本机工作区就绪')).toBeVisible();
    expect(screen.getByText('选择模型来源')).toBeVisible();
    expect(screen.getByText('本机依赖体检与完成')).toBeVisible();
    expect(await screen.findByText('C:\\Users\\34321\\SujiStudyAI')).toBeVisible();
    expect(screen.getByRole('button', { name: '开始配置' })).toBeVisible();
    expect(screen.queryByRole('heading', { name: '欢迎使用速吉学习' })).toBeNull();
    expect(screen.queryByRole('heading', { name: '把一学期的材料变成能追问的笔记' })).toBeNull();
  });
});
