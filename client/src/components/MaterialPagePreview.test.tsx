// @vitest-environment jsdom

import '@testing-library/jest-dom/vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { getMaterial, getMaterialPageText, setToken } from '../api';
import { clearLocalSlides, registerLocalSlide } from '../lib/localSlideCache';
import MaterialPagePreview from './MaterialPagePreview';

const pptx = vi.hoisted(() => ({
  init: vi.fn(),
  preview: vi.fn(),
  destroy: vi.fn(),
}));

vi.mock('pptx-preview', () => ({
  init: (...args: unknown[]) => {
    pptx.init(...args);
    return { preview: pptx.preview, destroy: pptx.destroy };
  },
}));

vi.mock('../api', async (importOriginal) => ({
  ...await importOriginal<typeof import('../api')>(),
  getMaterial: vi.fn(),
  getMaterialPageText: vi.fn(),
}));

beforeEach(() => {
  vi.clearAllMocks();
  vi.mocked(getMaterialPageText).mockReset();
  vi.mocked(getMaterialPageText).mockResolvedValue({ materialId: 3, pageNo: 1, blocks: [] });
  clearLocalSlides();
  setToken(null);
  pptx.init.mockReset();
  pptx.preview.mockReset().mockResolvedValue(undefined);
  pptx.destroy.mockReset();
  Object.defineProperties(HTMLDialogElement.prototype, {
    showModal: { configurable: true, value(this: HTMLDialogElement) { this.setAttribute('open', ''); } },
    close: { configurable: true, value(this: HTMLDialogElement) { this.removeAttribute('open'); } },
  });
  vi.mocked(getMaterial).mockResolvedValue({ id: 3, title: '课程讲义', materialType: 'LECTURE_PDF', pageCount: 2 });
});

afterEach(() => {
  cleanup();
  clearLocalSlides();
  setToken(null);
  pptx.init.mockReset();
  pptx.preview.mockReset().mockResolvedValue(undefined);
  pptx.destroy.mockReset();
  vi.restoreAllMocks();
});

describe('页面预览兜底', () => {
  it('图片加载失败时展示该页解析文本，并保留页码与翻页控件', async () => {
    vi.mocked(getMaterialPageText).mockResolvedValue({
      materialId: 3,
      pageNo: 1,
      blocks: [
        { type: 'TITLE', text: '第一章 绪论' },
        { type: 'PARAGRAPH', text: '这是第一页的解析正文。' },
      ],
    });
    render(<MaterialPagePreview materialId={3} initialPage={1} title="课程讲义" />);
    await screen.findByText('第 1 页，共 2 页');

    fireEvent.error(screen.getByRole('img'));

    const region = await screen.findByRole('region', { name: '第 1 页解析文本' });
    expect(within(region).getByText('第一章 绪论')).toBeVisible();
    expect(within(region).getByText('这是第一页的解析正文。')).toBeVisible();
    expect(screen.queryByRole('alert')).toBeNull();
    expect(screen.getByText('第 1 页，共 2 页')).toBeVisible();
    expect(screen.getByRole('button', { name: '下一页' })).toBeEnabled();
    expect(getMaterialPageText).toHaveBeenCalledWith(3, 1, expect.any(AbortSignal));
  });

  it('文本也拿不到时保留原来的错误提示与出处摘录', async () => {
    vi.mocked(getMaterialPageText).mockRejectedValue(new Error('页面文本缺失'));
    render(<MaterialPagePreview materialId={3} initialPage={1} title="课程讲义" snippet="出处页的证据摘录" />);
    await screen.findByText('第 1 页，共 2 页');

    fireEvent.error(screen.getByRole('img'));

    await waitFor(() => expect(screen.getByRole('alert')).toHaveTextContent('第 1 页图片加载失败'));
    expect(screen.getByText('出处页的证据摘录')).toBeVisible();
    expect(screen.queryByRole('region')).toBeNull();  });

  it('该页文本块为空时同样回落到错误提示', async () => {
    vi.mocked(getMaterialPageText).mockResolvedValue({ materialId: 3, pageNo: 2, blocks: [] });
    render(<MaterialPagePreview materialId={3} initialPage={2} title="课程讲义" />);
    await screen.findByText('第 2 页，共 2 页');

    fireEvent.error(screen.getByRole('img'));

    await waitFor(() => expect(screen.getByRole('alert')).toHaveTextContent('第 2 页图片加载失败'));
    expect(screen.queryByRole('region')).toBeNull();
  });

  it('翻页后按新页重新请求文本', async () => {
    vi.mocked(getMaterialPageText).mockImplementation(async (_id, page) => ({
      materialId: 3,
      pageNo: page,
      blocks: [{ type: 'PARAGRAPH', text: `第 ${page} 页正文` }],
    }));
    render(<MaterialPagePreview materialId={3} initialPage={1} title="课程讲义" />);
    await screen.findByText('第 1 页，共 2 页');

    fireEvent.error(screen.getByRole('img'));
    await screen.findByRole('region', { name: '第 1 页解析文本' });

    fireEvent.click(screen.getByRole('button', { name: '下一页' }));
    await screen.findByText('第 2 页，共 2 页');
    fireEvent.error(screen.getByRole('img'));

    const region = await screen.findByRole('region', { name: '第 2 页解析文本' });
    expect(within(region).getByText('第 2 页正文')).toBeVisible();
    expect(getMaterialPageText).toHaveBeenLastCalledWith(3, 2, expect.any(AbortSignal));
  });

  it('图片正常时不请求页面文本', async () => {
    render(<MaterialPagePreview materialId={3} initialPage={1} title="课程讲义" />);
    await screen.findByText('第 1 页，共 2 页');

    expect(screen.getByRole('img')).toHaveAttribute('src', '/api/materials/3/pages/1');
    expect(getMaterialPageText).not.toHaveBeenCalled();
  });
});

describe('PPTX 原样预览', () => {
  const slideFile = () => new File([new Uint8Array([1, 2, 3, 4])], 'chapter-1.pptx', {
    type: 'application/vnd.openxmlformats-officedocument.presentationml.presentation',
  });

  beforeEach(() => {
    Object.defineProperty(URL, 'createObjectURL', {
      configurable: true,
      writable: true,
      value: vi.fn(() => 'blob:local-slide-1'),
    });
    Object.defineProperty(URL, 'revokeObjectURL', { configurable: true, writable: true, value: vi.fn() });
    vi.mocked(getMaterial).mockResolvedValue({ id: 3, title: '第一章 绪论', materialType: 'SLIDE', pageCount: 12 });
  });

  it('本地缓存命中时渲染 PPTX 容器，按 16:9 初始化并传入原始字节', async () => {
    registerLocalSlide(3, slideFile());
    render(<MaterialPagePreview materialId={3} initialPage={1} title="课件" />);

    const region = await screen.findByRole('region', { name: 'PPTX 原样预览' });
    expect(region).toBeVisible();
    await waitFor(() => expect(region).toHaveAttribute('data-status', 'ready'));

    expect(pptx.init).toHaveBeenCalledTimes(1);
    const [container, options] = pptx.init.mock.calls[0] as [HTMLElement, { width: number; height: number }];
    expect(container).toHaveClass('preview-slide-canvas');
    expect(options.width).toBeGreaterThan(0);
    expect(options.height).toBe(Math.round(options.width * 9 / 16));
    expect(pptx.preview).toHaveBeenCalledTimes(1);
    expect(pptx.preview.mock.calls[0][0]).toBeInstanceOf(ArrayBuffer);
    expect(screen.queryByRole('img')).toBeNull();
    expect(getMaterialPageText).not.toHaveBeenCalled();
  });

  it('卸载时销毁渲染实例', async () => {
    registerLocalSlide(3, slideFile());
    const { unmount } = render(<MaterialPagePreview materialId={3} initialPage={1} title="课件" />);
    await waitFor(() => expect(pptx.init).toHaveBeenCalledTimes(1));

    unmount();
    expect(pptx.destroy).toHaveBeenCalledTimes(1);
  });

  it('点击放大后在弹窗内按视口宽度重新渲染，关闭时两个实例都销毁', async () => {
    registerLocalSlide(3, slideFile());
    const { unmount } = render(<MaterialPagePreview materialId={3} initialPage={1} title="课件" />);
    await waitFor(() => expect(pptx.init).toHaveBeenCalledTimes(1));

    fireEvent.click(screen.getByRole('button', { name: '放大查看 PPTX' }));

    const dialog = within(await screen.findByRole('dialog', { name: '放大查看 PPTX' }));
    expect(dialog.getByRole('button', { name: '关闭放大预览' })).toHaveFocus();
    await waitFor(() => expect(pptx.init).toHaveBeenCalledTimes(2));
    const [zoomContainer, zoomOptions] = pptx.init.mock.calls[1] as [HTMLElement, { width: number; height: number }];
    expect(zoomContainer).toHaveClass('preview-slide-canvas');
    // 弹窗内宽度取 min(视口宽度 - 2rem, 1400px)。
    expect(zoomOptions.width).toBe(Math.max(320, Math.min(window.innerWidth - 32, 1400)));
    expect(zoomOptions.height).toBe(Math.round(zoomOptions.width * 9 / 16));

    fireEvent(dialog.getByRole('button', { name: '关闭放大预览' }), new MouseEvent('click', { bubbles: true }));
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(screen.getByRole('button', { name: '放大查看 PPTX' })).toHaveFocus();

    unmount();
    // 默认视图与放大视图各销毁一次。
    expect(pptx.destroy).toHaveBeenCalledTimes(2);
  });

  it('缓存未命中时回退到页面图片与该页解析文本，不报错', async () => {
    vi.mocked(getMaterialPageText).mockResolvedValue({
      materialId: 3,
      pageNo: 1,
      blocks: [{ type: 'PARAGRAPH', text: '第一页的解析正文。' }],
    });
    render(<MaterialPagePreview materialId={3} initialPage={1} title="课件" />);
    await screen.findByText('第 1 页，共 12 页');

    expect(screen.queryByRole('region', { name: 'PPTX 原样预览' })).toBeNull();
    fireEvent.error(screen.getByRole('img'));

    const region = await screen.findByRole('region', { name: '第 1 页解析文本' });
    expect(within(region).getByText('第一页的解析正文。')).toBeVisible();
    expect(screen.queryByRole('alert')).toBeNull();
    expect(pptx.init).not.toHaveBeenCalled();
  });
});
