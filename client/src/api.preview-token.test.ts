import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { getToken, login, materialPreviewUrl, me, refreshPreviewToken, setToken } from './api';

const fetchMock = vi.fn<typeof fetch>();
const profile = {
  id: 3,
  username: 'student',
  role: 'USER',
  quota: { limit: 20, used: 0, remaining: 20 },
  llm: { configured: false, baseUrl: null, model: null, keyMask: null },
};

function jsonResponse(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
}

beforeEach(() => {
  setToken(null);
  fetchMock.mockReset();
  vi.stubGlobal('fetch', fetchMock);
});

afterEach(() => {
  setToken(null);
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

describe('材料短效预览凭证', () => {
  it('登录和账户信息载入内存预览凭证，主 JWT 只由授权头发送', async () => {
    fetchMock
      .mockResolvedValueOnce(jsonResponse({ token: 'main-session', previewToken: 'initial-preview', user: profile }))
      .mockResolvedValueOnce(jsonResponse({ ...profile, previewToken: 'profile-preview' }));

    await login('student', 'fixture-password');
    expect(getToken()).toBe('main-session');
    expect(materialPreviewUrl(5)).toBe('/api/materials/5/content?access_token=initial-preview');
    expect(materialPreviewUrl(5)).not.toContain('main-session');

    expect(await me()).toEqual(profile);
    expect(materialPreviewUrl(5, 2)).toBe('/api/materials/5/pages/2?access_token=profile-preview');
    expect(fetchMock.mock.calls[1][1]?.headers).toEqual(new Headers({ Authorization: 'Bearer main-session' }));
    expect(Object.values(localStorage)).toEqual(['main-session']);

    setToken('another-account', 'another-account');
    expect(materialPreviewUrl(5)).toBe('/api/materials/5/content');
    setToken(null);
    expect(materialPreviewUrl(5, 2)).toBe('/api/materials/5/pages/2');
  });

  it('过期预览凭证退出 URL，并合并同会话的并发续签请求', async () => {
    const now = Date.now();
    const makePreviewToken = (expiry: number) => `fixture.${btoa(JSON.stringify({ exp: expiry })).replace(/=+$/, '')}.sig`;
    const expired = makePreviewToken(Math.floor(now / 1000) - 1);
    const renewed = makePreviewToken(Math.floor(now / 1000) + 60);
    setToken('main-session', expired);
    expect(materialPreviewUrl(3, 2)).toBe('/api/materials/3/pages/2');

    fetchMock.mockResolvedValueOnce(jsonResponse({ previewToken: renewed }));
    const first = refreshPreviewToken();
    const second = refreshPreviewToken();
    expect(second).toBe(first);
    expect(await first).toBe(renewed);
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(fetchMock).toHaveBeenCalledWith('/api/auth/preview-token', expect.objectContaining({
      method: 'POST',
      headers: new Headers({ Authorization: 'Bearer main-session' }),
    }));
    expect(materialPreviewUrl(3, 2)).toBe(`/api/materials/3/pages/2?access_token=${renewed}`);
    expect(await refreshPreviewToken(expired)).toBe(renewed);
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('旧账户的个人资料和续签错误不会修改新会话', async () => {
    setToken('old-session', 'old-preview');
    let resolveProfile!: (value: Response) => void;
    let resolveRefresh!: (value: Response) => void;
    fetchMock
      .mockImplementationOnce(() => new Promise((resolve) => { resolveProfile = resolve; }))
      .mockImplementationOnce(() => new Promise((resolve) => { resolveRefresh = resolve; }));
    const pendingProfile = me();
    const pendingRefresh = refreshPreviewToken();

    setToken('new-session', 'new-preview');
    resolveProfile(jsonResponse({ ...profile, previewToken: 'old-profile-preview' }));
    resolveRefresh(jsonResponse({ error: '请重新登录。' }, 401));
    await expect(pendingProfile).resolves.toEqual(profile);
    await expect(pendingRefresh).rejects.toMatchObject({ status: 401 });
    expect(getToken()).toBe('new-session');
    expect(materialPreviewUrl(3)).toBe('/api/materials/3/content?access_token=new-preview');
  });

  it('清除会话后丢弃迟到的续签凭证', async () => {
    setToken('old-session');
    let resolveRefresh!: (value: Response) => void;
    fetchMock.mockImplementationOnce(() => new Promise((resolve) => { resolveRefresh = resolve; }));
    const pendingRefresh = refreshPreviewToken();

    setToken(null);
    resolveRefresh(jsonResponse({ previewToken: 'old-preview' }));
    await expect(pendingRefresh).resolves.toBeNull();
    expect(materialPreviewUrl(3)).toBe('/api/materials/3/content');
  });
});
