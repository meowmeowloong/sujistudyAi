import { act, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { setToken } from '../api';
import LoginPage from './LoginPage';

const fetchMock = vi.fn<typeof fetch>();

function jsonResponse(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
}

async function openRegistration(emailVerifyEnabled: boolean, registrationMode: 'jlu-email' | 'open' = 'jlu-email') {
  fetchMock.mockResolvedValueOnce(jsonResponse({
    deployMode: 'cloud',
    registrationMode,
    allowedEmailDomains: ['jlu.edu.cn'],
    accountManagementEnabled: true,
    emailVerifyEnabled,
  }));
  render(<LoginPage />);
  fireEvent.click(await screen.findByRole('button', { name: '注册账户' }));
}

beforeEach(() => {
  setToken(null);
  fetchMock.mockReset();
  vi.stubGlobal('fetch', fetchMock);
});

afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

describe('LoginPage 注册邮箱验证码', () => {
  it('关闭校验时使用现有邮箱注册表单', async () => {
    await openRegistration(false);
    fetchMock.mockResolvedValueOnce(jsonResponse({ id: 2, username: 'student', role: 'USER' }));
    expect(screen.queryByLabelText('邮箱验证码')).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: '发送验证码' })).not.toBeInTheDocument();
    fireEvent.change(screen.getByLabelText('邮箱'), { target: { value: 'student@jlu.edu.cn' } });
    fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'fixture-password' } });
    fireEvent.click(screen.getByRole('button', { name: '注册' }));

    expect(await screen.findByText('注册成功，请登录。')).toBeVisible();
    expect(fetchMock).toHaveBeenNthCalledWith(2, '/api/auth/register', expect.objectContaining({
      method: 'POST',
      body: JSON.stringify({ email: 'student@jlu.edu.cn', password: 'fixture-password' }),
    }));
  });

  it('启用校验时发送验证码，显示失败提示和 60 秒倒计时，并提交六位验证码', async () => {
    await openRegistration(true);
    const sendButton = screen.getByRole('button', { name: '发送验证码' });
    fireEvent.click(sendButton);
    expect(fetchMock).toHaveBeenCalledTimes(1);
    fireEvent.change(screen.getByLabelText('邮箱'), { target: { value: 'student@jlu.edu.cn' } });

    fetchMock.mockResolvedValueOnce(jsonResponse({ error: '发送过于频繁，请稍后重试。' }, 429));
    fireEvent.click(sendButton);
    expect(await screen.findByRole('alert')).toHaveTextContent('发送过于频繁，请稍后重试。');
    expect(sendButton).toBeEnabled();

    vi.useFakeTimers();
    fetchMock.mockResolvedValueOnce(new Response(null, { status: 204 }));
    await act(async () => fireEvent.click(sendButton));
    expect(screen.getByRole('status')).toHaveTextContent('验证码已发送，请查收邮件。');
    expect(screen.getByRole('button', { name: '60 秒后重发' })).toBeDisabled();
    expect(fetchMock).toHaveBeenNthCalledWith(3, '/api/auth/register/send-code', expect.objectContaining({
      method: 'POST',
      body: JSON.stringify({ email: 'student@jlu.edu.cn' }),
    }));

    act(() => vi.advanceTimersByTime(59_000));
    expect(screen.getByRole('button', { name: '1 秒后重发' })).toBeDisabled();
    act(() => vi.advanceTimersByTime(1_000));
    expect(screen.getByRole('button', { name: '发送验证码' })).toBeEnabled();
    vi.useRealTimers();

    fetchMock.mockResolvedValueOnce(jsonResponse({ id: 2, username: 'student', role: 'USER' }));
    fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'fixture-password' } });
    fireEvent.change(screen.getByLabelText('邮箱验证码'), { target: { value: '012345' } });
    fireEvent.click(screen.getByRole('button', { name: '注册' }));
    expect(await screen.findByText('注册成功，请登录。')).toBeVisible();
    expect(fetchMock).toHaveBeenNthCalledWith(4, '/api/auth/register', expect.objectContaining({
      method: 'POST',
      body: JSON.stringify({ email: 'student@jlu.edu.cn', password: 'fixture-password', verificationCode: '012345' }),
    }));
  });

  it('开放注册启用校验时同时提交用户名、邮箱和验证码', async () => {
    await openRegistration(true, 'open');
    fetchMock.mockResolvedValueOnce(jsonResponse({ id: 2, username: 'student', role: 'USER' }));
    fireEvent.change(screen.getByLabelText('用户名'), { target: { value: 'student' } });
    fireEvent.change(screen.getByLabelText('邮箱'), { target: { value: 'student@jlu.edu.cn' } });
    fireEvent.change(screen.getByLabelText('密码'), { target: { value: 'fixture-password' } });
    fireEvent.change(screen.getByLabelText('邮箱验证码'), { target: { value: '123456' } });
    fireEvent.click(screen.getByRole('button', { name: '注册' }));

    expect(await screen.findByText('注册成功，请登录。')).toBeVisible();
    expect(fetchMock).toHaveBeenNthCalledWith(2, '/api/auth/register', expect.objectContaining({
      method: 'POST',
      body: JSON.stringify({
        username: 'student', email: 'student@jlu.edu.cn', password: 'fixture-password', verificationCode: '123456',
      }),
    }));
  });
});
