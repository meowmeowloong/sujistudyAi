// @vitest-environment jsdom

import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  clearLocalSlides,
  getLocalSlideFile,
  getLocalSlideUrl,
  hasLocalSlide,
  isPreviewableSlideFile,
  registerLocalSlide,
  revokeLocalSlide,
} from './localSlideCache';

let seq = 0;
const originalCreateObjectURL = URL.createObjectURL;
const originalRevokeObjectURL = URL.revokeObjectURL;

function slideFile(name = 'chapter-1.pptx', type = 'application/vnd.openxmlformats-officedocument.presentationml.presentation') {
  return new File(['pptx'], name, { type });
}

beforeEach(() => {
  seq = 0;
  Object.defineProperty(URL, 'createObjectURL', {
    configurable: true,
    writable: true,
    value: vi.fn(() => `blob:local-slide-${++seq}`),
  });
  Object.defineProperty(URL, 'revokeObjectURL', {
    configurable: true,
    writable: true,
    value: vi.fn(),
  });
});

afterEach(() => {
  clearLocalSlides();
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

describe('本地 PPTX 会话缓存', () => {
  it('仅接受 .pptx 原文件，排除 .ppt 与其它文档', () => {
    expect(isPreviewableSlideFile(slideFile())).toBe(true);
    expect(isPreviewableSlideFile(slideFile('CH2.PPTX', ''))).toBe(true);
    expect(isPreviewableSlideFile(slideFile('legacy.ppt', 'application/vnd.ms-powerpoint'))).toBe(false);
    expect(isPreviewableSlideFile(slideFile('notes.pdf', 'application/pdf'))).toBe(false);
    expect(isPreviewableSlideFile(slideFile('README.md', ''))).toBe(false);
    expect(isPreviewableSlideFile(slideFile('noext', 'application/vnd.openxmlformats-officedocument.presentationml.presentation'))).toBe(true);
  });

  it('注册后可取到 ObjectURL 与原始文件，重复注册释放旧引用', () => {
    const file = slideFile();
    const first = registerLocalSlide(7, file);
    expect(first).toBe('blob:local-slide-1');
    expect(getLocalSlideUrl(7)).toBe('blob:local-slide-1');
    expect(getLocalSlideFile(7)).toBe(file);
    expect(hasLocalSlide(7)).toBe(true);

    const replacement = slideFile('chapter-1-v2.pptx');
    const second = registerLocalSlide(7, replacement);
    expect(second).toBe('blob:local-slide-2');
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:local-slide-1');
    expect(getLocalSlideFile(7)).toBe(replacement);
  });

  it('非 pptx 文件与非法材料 ID 不进入缓存', () => {
    expect(registerLocalSlide(8, slideFile('legacy.ppt', 'application/vnd.ms-powerpoint'))).toBeNull();
    expect(registerLocalSlide(0, slideFile())).toBeNull();
    expect(hasLocalSlide(8)).toBe(false);
    expect(URL.createObjectURL).not.toHaveBeenCalled();
  });

  it('单个撤销与全量清空都释放 ObjectURL', () => {
    registerLocalSlide(9, slideFile());
    registerLocalSlide(10, slideFile());

    revokeLocalSlide(9);
    expect(getLocalSlideUrl(9)).toBeNull();
    expect(getLocalSlideFile(9)).toBeNull();
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:local-slide-1');

    clearLocalSlides();
    expect(hasLocalSlide(10)).toBe(false);
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:local-slide-2');
  });

  it('页面非持久化卸载时清理，持久化卸载时保留', () => {
    registerLocalSlide(11, slideFile());
    window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true }));
    expect(getLocalSlideUrl(11)).toBe('blob:local-slide-1');

    window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: false }));
    expect(getLocalSlideUrl(11)).toBeNull();
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:local-slide-1');

    registerLocalSlide(12, slideFile());
    window.dispatchEvent(new Event('beforeunload'));
    expect(getLocalSlideUrl(12)).toBeNull();
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:local-slide-2');
  });
});
