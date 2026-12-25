// @vitest-environment jsdom

import '@testing-library/jest-dom/vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { getMaterial, getMaterialPageText, listQuestions, setToken } from '../api';
import type { PackEvidence } from '../api';
import { clearLocalVideos, getLocalVideoUrl, registerLocalVideo } from '../lib/localVideoCache';
import PreviewPanel from './PreviewPanel';

vi.mock('../api', async (importOriginal) => ({
  ...await importOriginal<typeof import('../api')>(),
  getMaterial: vi.fn(),
  getMaterialPageText: vi.fn(),
  listQuestions: vi.fn(),
}));

const slideEvidence: PackEvidence = {
  id: 1,
  evType: 'SLIDE',
  locatorJson: JSON.stringify({ materialId: 3, slide: 2 }),
  snippet: '出处页的证据摘录',
  status: 'DONE',
  reason: null,
};

beforeEach(() => {
  vi.clearAllMocks();
  setToken(null);
  vi.mocked(getMaterialPageText).mockResolvedValue({ materialId: 3, pageNo: 2, blocks: [] });
  // 出处标题现在取自材料真实标题，默认给一个与用例标题一致的材料。
  vi.mocked(getMaterial).mockResolvedValue({ id: 5, title: '课堂录像', materialType: 'VIDEO' });
  Object.defineProperties(HTMLDialogElement.prototype, {
    showModal: { configurable: true, value(this: HTMLDialogElement) { this.setAttribute('open', ''); } },
    close: { configurable: true, value(this: HTMLDialogElement) { this.removeAttribute('open'); } },
  });
});

afterEach(() => {
  cleanup();
  setToken(null);
  clearLocalVideos();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

describe('出处预览', () => {
  it('未选择预览内容时渲染原文对照空态且不抢焦点', () => {
    const active = document.createElement('button');
    document.body.append(active);
    active.focus();
    try {
      render(<PreviewPanel selection={null} onClose={vi.fn()} onOpenSummary={vi.fn()} />);
      const panel = screen.getByRole('complementary', { name: '原文对照' });
      expect(panel).toBeVisible();
      expect(panel).toHaveTextContent('已开启三栏对照阅读。点击左侧讲义中的证据胶囊、老师课堂叮嘱或历年原题，即可在此并排对照原文、课件与录像。');
      expect(within(panel).getByRole('button', { name: '关闭预览' })).toBeVisible();
      expect(screen.getByRole('heading', { name: '原文对照' })).not.toHaveFocus();
      expect(active).toHaveFocus();
    } finally {
      active.remove();
    }
  });

  it('打开时聚焦面板标题，按材料实际页数翻页，退出原图后回到缩略图', async () => {
    vi.mocked(getMaterial).mockResolvedValue({ id: 3, title: '网络课件', materialType: 'SLIDE', pageCount: 3 });
    const onClose = vi.fn();
    render(<PreviewPanel selection={{ kind: 'evidence', evidence: slideEvidence, title: '网络课件' }}
      onClose={onClose} onOpenSummary={vi.fn()} />);
    expect(screen.getByRole('heading', { name: '出处预览' })).toHaveFocus();
    await screen.findByText('第 2 页，共 3 页');
    fireEvent.click(screen.getByRole('button', { name: '放大查看第 2 页' }));

    const dialog = within(screen.getByRole('dialog', { name: '原图预览' }));
    expect(dialog.getByRole('button', { name: '关闭原图预览' })).toHaveFocus();
    const next = dialog.getByRole('button', { name: '下一页' });
    fireEvent.click(next);
    expect(next).toBeDisabled();
    expect(dialog.getByRole('img')).toHaveAttribute('src', '/api/materials/3/pages/3');
    fireEvent(screen.getByRole('dialog'), new Event('cancel', { cancelable: true }));
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(screen.getByRole('button', { name: '放大查看第 3 页' })).toHaveFocus();

    fireEvent.click(screen.getByRole('button', { name: '上一页' }));
    fireEvent.error(screen.getByRole('img'));
    expect(await screen.findByRole('alert')).toHaveTextContent('第 2 页图片加载失败');
    expect(screen.getByText('出处页的证据摘录')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '关闭预览' }));
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it('按题号与摘录查找原题，并以列表呈现选项', async () => {
    vi.mocked(getMaterial).mockResolvedValue({ id: 3, title: '期末真题', materialType: 'PAST_EXAM', pageCount: 4 });
    vi.mocked(listQuestions).mockResolvedValue([
      { id: 1, questionNo: '2', stem: '另一部分同题号的题目', optionsJson: null, answer: null, section: null },
      { id: 2, questionNo: '2', stem: '以下哪种协议提供可靠传输？', answer: 'A', section: null,
        optionsJson: JSON.stringify([{ label: 'A', content: 'TCP' }, { label: 'B', content: 'UDP' }]) },
    ]);
    const evidence: PackEvidence = { ...slideEvidence, evType: 'PAST_EXAM',
      locatorJson: JSON.stringify({ materialId: 3, question: '2' }), snippet: '哪种协议提供可靠传输' };
    render(<PreviewPanel selection={{ kind: 'evidence', evidence }} onClose={vi.fn()} onOpenSummary={vi.fn()} />);
    const options = within(await screen.findByRole('list', { name: '题目选项' })).getAllByRole('listitem');
    expect(options).toHaveLength(2);
    expect(options[0]).toHaveTextContent(/A.*TCP/);
    expect(options[1]).toHaveTextContent(/B.*UDP/);
    expect(screen.getByText('以下哪种协议提供可靠传输？')).toBeVisible();
    // 面向用户的标题用材料真实标题，不出现「材料 3 · 题号 2」这类内部标识。
    expect(screen.getByRole('heading', { name: '期末真题 · 第 2 题' })).toBeVisible();
    expect(screen.queryByText(/材料 3/)).toBeNull();
  });

  it('题目带页号时可一键定位到原文件页', async () => {
    vi.mocked(getMaterial).mockResolvedValue({ id: 3, title: '期末真题', materialType: 'PAST_EXAM', pageCount: 4 });
    vi.mocked(listQuestions).mockResolvedValue([
      { id: 7, questionNo: '13', stem: '第 13 题的题干正文。', optionsJson: null, answer: null, section: null,
        pageNo: 3 },
    ]);
    const evidence: PackEvidence = { ...slideEvidence, evType: 'PAST_EXAM',
      locatorJson: JSON.stringify({ materialId: 3, question: '13' }), snippet: null };
    render(<PreviewPanel selection={{ kind: 'evidence', evidence }} onClose={vi.fn()} onOpenSummary={vi.fn()} />);

    fireEvent.click(await screen.findByRole('button', { name: '定位到第 3 页' }));

    expect(await screen.findByText('第 3 页，共 4 页')).toBeVisible();
    expect(screen.getByRole('heading', { name: '期末真题 · 第 3 页' })).toBeVisible();
    expect(screen.getByRole('button', { name: '放大查看第 3 页' })).toBeVisible();
  });

  it('PDF 引用页在凭证可用后加载，缩略图和原图使用同一短效地址', async () => {
    const evidence: PackEvidence = { ...slideEvidence, evType: 'LECTURE_PAGE',
      locatorJson: JSON.stringify({ materialId: 3, page: 2 }) };
    setToken('main-session');
    let resolveRefresh!: (response: Response) => void;
    const fetchMock = vi.fn(() => new Promise<Response>((resolve) => { resolveRefresh = resolve; }));
    vi.stubGlobal('fetch', fetchMock);
    vi.mocked(getMaterial).mockResolvedValue({ id: 3, title: '课程讲义', materialType: 'LECTURE_PDF', pageCount: 3 });

    render(<PreviewPanel selection={{ kind: 'evidence', evidence, title: '课程讲义' }}
      onClose={vi.fn()} onOpenSummary={vi.fn()} />);
    expect(screen.queryByRole('img')).not.toBeInTheDocument();
    expect(screen.getByText('正在加载第 2 页图片…')).toBeVisible();
    await act(async () => resolveRefresh(new Response(JSON.stringify({ previewToken: 'page-preview' }))));
    const src = '/api/materials/3/pages/2?access_token=page-preview';
    expect(screen.getByRole('img')).toHaveAttribute('src', src);
    fireEvent.click(screen.getByRole('button', { name: '放大查看第 2 页' }));
    expect(within(screen.getByRole('dialog')).getByRole('img')).toHaveAttribute('src', src);
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('视频证据定位到引用起点，并能点击时间跳转', () => {
    const evidence: PackEvidence = { ...slideEvidence, evType: 'VIDEO_ASR',
      locatorJson: JSON.stringify({ materialId: 5, startMs: 5000, endMs: 9000 }) };
    render(<PreviewPanel selection={{ kind: 'evidence', evidence, title: '课堂录像' }}
      onClose={vi.fn()} onOpenSummary={vi.fn()} />);
    const player = screen.getByLabelText('课堂录像') as HTMLVideoElement;
    fireEvent.loadedMetadata(player);
    expect(player.currentTime).toBe(5);
    const play = vi.spyOn(player, 'play').mockResolvedValue(undefined);
    fireEvent.click(screen.getByRole('button', { name: '播放终点 00:09' }));
    expect(player.currentTime).toBe(9);
    expect(play).toHaveBeenCalledTimes(1);
  });

  it('打开总结前暂停出处视频，保留当前播放位置和出处摘录', () => {
    const evidence = { ...slideEvidence, evType: 'VIDEO_ASR',
      locatorJson: JSON.stringify({ materialId: 5, startMs: 5000 }) };
    const onOpenSummary = vi.fn();
    render(<PreviewPanel selection={{ kind: 'evidence', evidence, title: '课堂录像' }}
      onClose={vi.fn()} onOpenSummary={onOpenSummary} />);
    const player = screen.getByLabelText('课堂录像') as HTMLVideoElement;
    player.currentTime = 7;
    vi.spyOn(player, 'paused', 'get').mockReturnValue(false);
    const pause = vi.spyOn(player, 'pause').mockImplementation(() => {});
    const trigger = screen.getByRole('button', { name: '视频总结' });
    fireEvent.click(trigger);
    expect(pause).toHaveBeenCalledOnce();
    expect(onOpenSummary).toHaveBeenCalledWith({ id: 5, title: '课堂录像', materialType: 'VIDEO' }, trigger);
    expect(player.currentTime).toBe(7);
    expect(screen.getByRole('button', { name: '播放起点 00:05' })).toBeVisible();
    fireEvent.error(player);
    expect(screen.getByRole('alert')).toHaveTextContent('视频加载失败。');
    expect(screen.getByText('出处页的证据摘录')).toBeVisible();
  });

  it('视频凭证过期后跳转会续签并恢复定位', async () => {
    let now = Date.now();
    vi.spyOn(Date, 'now').mockImplementation(() => now);
    const makePreviewToken = (seconds: number) =>
      `fixture.${btoa(JSON.stringify({ exp: Math.floor(now / 1000) + seconds })).replace(/=+$/, '')}.sig`;
    const initialToken = makePreviewToken(5);
    const nextToken = makePreviewToken(60);
    setToken('main-session', initialToken);
    const fetchMock = vi.fn().mockResolvedValue(new Response(JSON.stringify({ previewToken: nextToken })));
    vi.stubGlobal('fetch', fetchMock);
    const evidence: PackEvidence = { ...slideEvidence, evType: 'VIDEO_ASR',
      locatorJson: JSON.stringify({ materialId: 5, startMs: 5000 }) };
    render(<PreviewPanel selection={{ kind: 'evidence', evidence, title: '课堂录像' }}
      onClose={vi.fn()} onOpenSummary={vi.fn()} />);
    const player = screen.getByLabelText('课堂录像') as HTMLVideoElement;
    expect(player).toHaveAttribute('src', `/api/materials/5/content?access_token=${initialToken}`);
    expect(fetchMock).not.toHaveBeenCalled();

    now += 6_000;
    player.currentTime = 20;
    fireEvent.seeking(player);
    await waitFor(() => expect(player).toHaveAttribute('src', `/api/materials/5/content?access_token=${nextToken}`));
    player.currentTime = 0;
    fireEvent.loadedMetadata(player);
    expect(player.currentTime).toBe(20);
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('命中本地 ObjectURL 时优先直播，首次播放出错无感回退服务端地址并撤销本地引用', () => {
    const originalCreate = URL.createObjectURL;
    const originalRevoke = URL.revokeObjectURL;
    Object.defineProperty(URL, 'createObjectURL', {
      configurable: true,
      writable: true,
      value: vi.fn(() => 'blob:preview-local-5'),
    });
    Object.defineProperty(URL, 'revokeObjectURL', {
      configurable: true,
      writable: true,
      value: vi.fn(),
    });
    try {
      registerLocalVideo(5, new File(['mp4'], '课堂录像.mp4', { type: 'video/mp4' }));
      const evidence: PackEvidence = {
        ...slideEvidence,
        evType: 'VIDEO_ASR',
        locatorJson: JSON.stringify({ materialId: 5, startMs: 5000, endMs: 9000 }),
      };
      render(<PreviewPanel selection={{ kind: 'evidence', evidence, title: '课堂录像' }}
        onClose={vi.fn()} onOpenSummary={vi.fn()} />);

      const player = screen.getByLabelText('课堂录像') as HTMLVideoElement;
      expect(player).toHaveAttribute('src', 'blob:preview-local-5');
      fireEvent.loadedMetadata(player);
      expect(player.currentTime).toBe(5);

      fireEvent.error(player);
      expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:preview-local-5');
      expect(getLocalVideoUrl(5)).toBeNull();
      expect(player).toHaveAttribute('src', '/api/materials/5/content');
      expect(screen.queryByRole('alert')).toBeNull();

      fireEvent.error(player);
      expect(screen.getByRole('alert')).toHaveTextContent('视频加载失败。');
    } finally {
      clearLocalVideos();
      if (originalCreate) {
        Object.defineProperty(URL, 'createObjectURL', { configurable: true, writable: true, value: originalCreate });
      } else {
        delete (URL as unknown as Record<string, unknown>).createObjectURL;
      }
      if (originalRevoke) {
        Object.defineProperty(URL, 'revokeObjectURL', { configurable: true, writable: true, value: originalRevoke });
      } else {
        delete (URL as unknown as Record<string, unknown>).revokeObjectURL;
      }
    }
  });
});
