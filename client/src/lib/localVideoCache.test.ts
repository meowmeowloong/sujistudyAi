// @vitest-environment jsdom

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { deleteMaterial, setToken, subscribeToToken } from '../api';
import {
  clearLocalVideos,
  getLocalVideoUrl,
  isDirectlyPlayableVideoFile,
  registerLocalVideo,
  revokeLocalVideo,
} from './localVideoCache';

let seq = 0;
const originalCreateObjectURL = URL.createObjectURL;
const originalRevokeObjectURL = URL.revokeObjectURL;
const originalFetch = globalThis.fetch;

beforeEach(() => {
  seq = 0;
  window.localStorage.clear();
  Object.defineProperty(URL, 'createObjectURL', {
    configurable: true,
    writable: true,
    value: vi.fn(() => `blob:local-video-${++seq}`),
  });
  Object.defineProperty(URL, 'revokeObjectURL', {
    configurable: true,
    writable: true,
    value: vi.fn(),
  });
});

afterEach(() => {
  clearLocalVideos();
  window.localStorage.clear();
  globalThis.fetch = originalFetch;
  if (originalCreateObjectURL) {
    Object.defineProperty(URL, 'createObjectURL', { configurable: true, writable: true, value: originalCreateObjectURL });
  } else {
    delete (URL as unknown as Record<string, unknown>).createObjectURL;
  }
  if (originalRevokeObjectURL) {
    Object.defineProperty(URL, 'revokeObjectURL', { configurable: true, writable: true, value: originalRevokeObjectURL });
  } else {
    delete (URL as unknown as Record<string, unknown>).revokeObjectURL;
  }
  vi.restoreAllMocks();
});

describe('本地视频会话缓存', () => {
  it('仅允许原生可播 MP4 与 M4V 进入本地直播缓存，排除需兼容回退格式', () => {
    expect(isDirectlyPlayableVideoFile(new File(['a'], 'lecture.mp4', { type: 'video/mp4' }))).toBe(true);
    expect(isDirectlyPlayableVideoFile(new File(['a'], 'lecture.mp4', { type: '' }))).toBe(true);
    expect(isDirectlyPlayableVideoFile(new File(['a'], 'lecture.M4V', { type: '' }))).toBe(true);
    expect(isDirectlyPlayableVideoFile(new File(['a'], 'lecture.mkv', { type: '' }))).toBe(false);
    expect(isDirectlyPlayableVideoFile(new File(['a'], 'lecture.mkv', { type: 'video/mp4' }))).toBe(false);
    expect(isDirectlyPlayableVideoFile(new File(['a'], 'lecture.avi', { type: 'video/x-msvideo' }))).toBe(false);
    expect(isDirectlyPlayableVideoFile(new File(['a'], 'lecture.flv', { type: 'video/x-flv' }))).toBe(false);
    expect(isDirectlyPlayableVideoFile(new File(['a'], 'slides.pdf', { type: 'application/pdf' }))).toBe(false);
  });

  it('注册、重复覆盖、单个撤销与全量清空均正确释放 ObjectURL', () => {
    const file = new File(['mp4'], 'clip.mp4', { type: 'video/mp4' });
    const first = registerLocalVideo(10, file);
    expect(first).toBe('blob:local-video-1');
    expect(getLocalVideoUrl(10)).toBe('blob:local-video-1');

    const replaced = registerLocalVideo(10, file);
    expect(replaced).toBe('blob:local-video-2');
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:local-video-1');

    const second = registerLocalVideo(11, file);
    expect(second).toBe('blob:local-video-3');

    revokeLocalVideo(10);
    expect(getLocalVideoUrl(10)).toBeNull();
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:local-video-2');

    clearLocalVideos();
    expect(getLocalVideoUrl(11)).toBeNull();
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:local-video-3');
  });

  it('删除材料成功后释放对应 ObjectURL，失败时保留；退出登录时清空全部缓存', async () => {
    const file = new File(['mp4'], 'clip.mp4', { type: 'video/mp4' });
    setToken('token-1');
    registerLocalVideo(21, file);
    registerLocalVideo(22, file);

    globalThis.fetch = vi.fn().mockResolvedValueOnce(new Response(JSON.stringify({ error: '服务器异常' }), {
      status: 500,
      headers: { 'Content-Type': 'application/json' },
    }));
    await expect(deleteMaterial(21)).rejects.toThrow('服务器异常');
    expect(getLocalVideoUrl(21)).toBe('blob:local-video-1');

    globalThis.fetch = vi.fn().mockResolvedValueOnce(new Response(null, { status: 204 }));
    await deleteMaterial(21);
    expect(getLocalVideoUrl(21)).toBeNull();
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:local-video-1');
    expect(getLocalVideoUrl(22)).toBe('blob:local-video-2');

    setToken(null);
    expect(getLocalVideoUrl(22)).toBeNull();
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:local-video-2');
  });

  it('跨标签页变更或清空 token 以及页面非持久化卸载时清理本地视频缓存', () => {
    const file = new File(['mp4'], 'clip.mp4', { type: 'video/mp4' });
    const listener = vi.fn();
    const unsubscribe = subscribeToToken(listener);
    try {
      registerLocalVideo(31, file);
      window.dispatchEvent(new StorageEvent('storage', {
        key: 'sujistudy.token',
        oldValue: 'token-1',
        newValue: null,
        storageArea: window.localStorage,
      }));
      expect(listener).toHaveBeenCalledTimes(1);
      expect(getLocalVideoUrl(31)).toBeNull();
      expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:local-video-1');

      registerLocalVideo(32, file);
      window.dispatchEvent(new StorageEvent('storage', {
        key: 'sujistudy.token',
        oldValue: 'token-1',
        newValue: 'token-2',
        storageArea: window.localStorage,
      }));
      expect(listener).toHaveBeenCalledTimes(2);
      expect(getLocalVideoUrl(32)).toBeNull();
      expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:local-video-2');
    } finally {
      unsubscribe();
    }

    registerLocalVideo(33, file);
    window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true }));
    expect(getLocalVideoUrl(33)).toBe('blob:local-video-3');

    window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: false }));
    expect(getLocalVideoUrl(33)).toBeNull();
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:local-video-3');

    registerLocalVideo(34, file);
    window.dispatchEvent(new Event('beforeunload'));
    expect(getLocalVideoUrl(34)).toBeNull();
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:local-video-4');
  });
});
