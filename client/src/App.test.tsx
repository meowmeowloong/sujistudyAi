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
