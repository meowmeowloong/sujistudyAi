// @vitest-environment jsdom
import '@testing-library/jest-dom/vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { getFlashcardProgress, saveFlashcardProgress } from '../api';
import type { FlashcardProgressItem, PackView } from '../api';
import FlashcardsView from './FlashcardsView';

vi.mock('../api', async (importOriginal) => ({
  ...await importOriginal<typeof import('../api')>(),
  getFlashcardProgress: vi.fn(),
  saveFlashcardProgress: vi.fn(),
}));

const pack: PackView = {
  pack: { id: 1, runId: 'run-1', title: '计算机网络', status: 'DONE', structureJson: null },
  points: [
    {
      point: {
        id: 11, packId: 1, section: '传输层', pointName: 'TCP 握手', conclusion: '建立**可靠连接**。',
        status: 'DONE', orderIndex: 1, pastExamHits: 2,
      },
      evidences: [
        {
          id: 1, pointId: 11, evType: 'SLIDE', locatorJson: '{}', snippet: '三次握手同步序列号',
          status: 'DONE', reason: null,
        },
      ],
    },
    {
      point: {
        id: 12, packId: 1, section: '应用层', pointName: 'HTTP 缓存', conclusion: '减少重复传输。',
        status: 'DONE', orderIndex: 2,
      },
      evidences: [],
    },
  ],
  quickRefs: [],
  contrasts: [
    {
      id: 5, title: null, leftName: 'TCP', leftDesc: '面向连接', rightName: 'UDP', rightDesc: '无连接',
      leftEvidence: [], rightEvidence: [],
    },
  ],
  supplements: [],
  emphases: [
    {
      id: 31, packId: 1, materialId: 5, pointId: 11, category: 'MUST_TEST',
      summary: '必考', startMs: 0, endMs: 1000, orderIndex: 1,
    },
  ],
};

const dueProgress: FlashcardProgressItem[] = [
  {
    cardKey: 'point-11', intervalTag: 'TODAY', nextReviewAt: '2020-01-01T00:00:00.000Z',
    updatedAt: '2026-12-01T00:00:00.000Z',
  },
  {
    cardKey: 'point-12', intervalTag: 'SEVEN_DAYS', nextReviewAt: '2099-01-01T00:00:00.000Z',
    updatedAt: '2026-12-01T00:00:00.000Z',
  },
];

beforeEach(() => {
  vi.mocked(getFlashcardProgress).mockResolvedValue({ runId: 'run-1', items: dueProgress });
  vi.mocked(saveFlashcardProgress).mockImplementation(async (runId, cardKey, intervalTag) => {
    const item: FlashcardProgressItem = {
      cardKey, intervalTag, nextReviewAt: '2099-01-01T00:00:00.000Z', updatedAt: '2026-12-01T00:00:00.000Z',
    };
    return { runId, item, items: [item] };
  });
});

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.resetAllMocks();
});

describe('FlashcardsView', () => {
  it('仅在 active 为 true 时请求闪卡进度并展示加载提示与卡片', async () => {
    let resolveProgress!: (value: Awaited<ReturnType<typeof getFlashcardProgress>>) => void;
    vi.mocked(getFlashcardProgress).mockReturnValue(new Promise((resolve) => { resolveProgress = resolve; }));

    const { rerender } = render(<FlashcardsView pack={pack} active={false} />);
    expect(getFlashcardProgress).not.toHaveBeenCalled();

    rerender(<FlashcardsView pack={pack} active />);
    expect(getFlashcardProgress).toHaveBeenCalledWith('run-1', expect.any(AbortSignal));
    expect(await screen.findByText('正在加载闪卡进度…')).toBeVisible();

    await act(async () => { resolveProgress({ runId: 'run-1', items: dueProgress }); });
    expect(await screen.findByText('第 1 / 3 张 · 今日待复习 2 张')).toBeVisible();
    expect(screen.getByText(/TCP 握手/)).toBeVisible();
    expect(screen.getByRole('button', { name: '点击翻看答案' })).toBeVisible();
    expect(screen.getByRole('button', { name: '导出 Anki CSV' })).toBeEnabled();
  });

  it('翻面后按三档间隔保存进度并自动推进到下一张闪卡', async () => {
    render(<FlashcardsView pack={pack} active />);
    await screen.findByText('第 1 / 3 张 · 今日待复习 2 张');

    fireEvent.click(screen.getByRole('button', { name: '点击翻看答案' }));
    expect(screen.getByText('可靠连接')).toBeVisible();
    expect(screen.getByText('三次握手同步序列号')).toBeVisible();
    expect(screen.getByRole('button', { name: '今天再看' })).toBeVisible();
    expect(screen.getByRole('button', { name: '3 天后' })).toBeVisible();
    expect(screen.getByRole('button', { name: '7 天后' })).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: '今天再看' }));
    await waitFor(() => expect(saveFlashcardProgress).toHaveBeenCalledWith('run-1', 'point-11', 'TODAY'));
    expect(await screen.findByText(/HTTP 缓存/)).toBeVisible();
    expect(screen.getByText('第 2 / 3 张 · 今日待复习 1 张')).toBeVisible();
    expect(screen.getByRole('button', { name: '点击翻看答案' })).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: '点击翻看答案' }));
    expect(screen.getByText('减少重复传输。')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '3 天后' }));
    await waitFor(() => expect(saveFlashcardProgress).toHaveBeenCalledWith('run-1', 'point-12', 'THREE_DAYS'));
    expect(await screen.findByText('易错辨析：TCP vs UDP')).toBeVisible();
    expect(screen.getByText('第 3 / 3 张 · 今日待复习 1 张')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: '点击翻看答案' }));
    expect(screen.getByText('【TCP】面向连接')).toBeVisible();
    expect(screen.getByText('【UDP】无连接')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '7 天后' }));
    await waitFor(() => expect(saveFlashcardProgress).toHaveBeenCalledWith('run-1', 'contrast-5', 'SEVEN_DAYS'));
    expect(await screen.findByText('第 1 / 3 张 · 今日待复习 0 张')).toBeVisible();
  });

  it('支持今日待复习筛选与上一张、下一张切换', async () => {
    render(<FlashcardsView pack={pack} active />);
    await screen.findByText('第 1 / 3 张 · 今日待复习 2 张');

    fireEvent.click(screen.getByRole('button', { name: '今日待复习' }));
    expect(screen.getByRole('button', { name: '今日待复习' })).toHaveAttribute('aria-pressed', 'true');
    expect(screen.getByText('第 1 / 2 张 · 今日待复习 2 张')).toBeVisible();
    expect(screen.getByText(/TCP 握手/)).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: /下一张/ }));
    expect(screen.getByText('易错辨析：TCP vs UDP')).toBeVisible();
    expect(screen.getByText('第 2 / 2 张 · 今日待复习 2 张')).toBeVisible();
    expect(screen.queryByText(/HTTP 缓存/)).toBeNull();

    fireEvent.click(screen.getByRole('button', { name: /上一张/ }));
    expect(screen.getByText(/TCP 握手/)).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: '全部卡片' }));
    expect(screen.getByText('第 1 / 3 张 · 今日待复习 2 张')).toBeVisible();
  });

  it('进度接口失败时给出可重试提示且允许本地翻面', async () => {
    vi.mocked(getFlashcardProgress)
      .mockRejectedValueOnce(new Error('网络异常'))
      .mockResolvedValueOnce({ runId: 'run-1', items: [] });

    render(<FlashcardsView pack={pack} active />);
    expect(await screen.findByRole('alert')).toHaveTextContent('网络异常');
    expect(screen.getByRole('button', { name: '点击翻看答案' })).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: '点击翻看答案' }));
    expect(screen.getByText('可靠连接')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: '重试' }));
    expect(getFlashcardProgress).toHaveBeenCalledTimes(2);
    expect(await screen.findByText('第 1 / 3 张 · 今日待复习 3 张')).toBeVisible();
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('点击导出按钮下载当前闪卡 CSV 并回收对象地址', async () => {
    const originalCreate = URL.createObjectURL;
    const originalRevoke = URL.revokeObjectURL;
    let clickedDownload = '';
    Object.defineProperty(URL, 'createObjectURL', {
      configurable: true,
      writable: true,
      value: vi.fn(() => 'blob:flashcards-1'),
    });
    Object.defineProperty(URL, 'revokeObjectURL', { configurable: true, writable: true, value: vi.fn() });
    const clickSpy = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      clickedDownload = this.download;
    });

    try {
      render(<FlashcardsView pack={pack} active />);
      await screen.findByText('第 1 / 3 张 · 今日待复习 2 张');
      fireEvent.click(screen.getByRole('button', { name: '导出 Anki CSV' }));
      expect(URL.createObjectURL).toHaveBeenCalledTimes(1);
      expect(clickedDownload).toBe('计算机网络.csv');
      expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:flashcards-1');
    } finally {
      clickSpy.mockRestore();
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

  it('没有闪卡时禁用导出按钮', async () => {
    render(<FlashcardsView pack={{ ...pack, points: [], contrasts: [] }} active />);
    expect(await screen.findByText('第 0 / 0 张 · 今日待复习 0 张')).toBeVisible();
    expect(screen.getByRole('button', { name: '导出 Anki CSV' })).toBeDisabled();
    expect(screen.getByText('暂无闪卡。')).toBeVisible();
  });
});
