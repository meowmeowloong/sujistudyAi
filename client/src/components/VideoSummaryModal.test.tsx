import { StrictMode, useState } from 'react';
import { act, fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { getVideoSummary, regenerateVideoSummary } from '../api';
import type { Material, VideoSummary } from '../api';
import { clearLocalVideos, getLocalVideoUrl, registerLocalVideo } from '../lib/localVideoCache';
import VideoSummaryModal from './VideoSummaryModal';

vi.mock('../api', async (importOriginal) => ({
  ...await importOriginal<typeof import('../api')>(),
  getVideoSummary: vi.fn(), regenerateVideoSummary: vi.fn(),
}));

const video: Material = { id: 5, title: '课堂录像', materialType: 'VIDEO' };
const ready: VideoSummary = {
  status: 'READY', error: null,
  sentences: [
    { text: '视频片段一', startMs: 0, endMs: 2000 },
    { text: '视频片段二', startMs: 2000, endMs: 3000 },
    { text: '视频片段三', startMs: 4125, endMs: 5000 },
  ],
};

function ModalExample() {
  const [trigger, setTrigger] = useState<HTMLElement | null>(null);
  return <>
    <button type="button" onClick={(event) => setTrigger(event.currentTarget)}>打开视频总结</button>
    {trigger && <VideoSummaryModal material={video} trigger={trigger} onClose={() => setTrigger(null)} />}
  </>;
}

function openSummary() {
  render(<StrictMode><ModalExample /></StrictMode>);
  const trigger = screen.getByRole('button', { name: '打开视频总结' });
  fireEvent.click(trigger);
  return { trigger, dialog: screen.getByRole('dialog', { name: '视频总结' }) };
}

beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(getVideoSummary).mockResolvedValue(ready);
});

afterEach(() => {
  clearLocalVideos();
  vi.restoreAllMocks();
  vi.useRealTimers();
});

describe('视频总结弹窗', () => {
  it.each(['关闭按钮', 'Esc', '遮罩'])('通过%s关闭，暂停播放并把焦点还给入口', async (method) => {
    const { trigger, dialog } = openSummary();
    const close = within(dialog).getByRole('button', { name: '关闭视频总结' });
    expect(close).toHaveFocus();
    expect(await within(dialog).findByText('视频片段一')).toBeVisible();
    const player = within(dialog).getByLabelText(video.title) as HTMLVideoElement;
    vi.spyOn(player, 'paused', 'get').mockReturnValue(false);
    const pause = vi.spyOn(player, 'pause').mockImplementation(() => {});

    if (method === '关闭按钮') fireEvent.click(close);
    if (method === 'Esc') fireEvent(dialog, new Event('cancel', { cancelable: true }));
    if (method === '遮罩') {
      vi.spyOn(dialog, 'getBoundingClientRect').mockReturnValue(new DOMRect(50, 50, 300, 250));
      const backdrop = { clientX: 20, clientY: 80 };
      fireEvent.mouseDown(dialog, backdrop);
      fireEvent.mouseUp(dialog, backdrop);
      fireEvent.click(dialog, backdrop);
    }

    expect(screen.queryByRole('dialog')).toBeNull();
    expect(pause).toHaveBeenCalledOnce();
    expect(trigger).toHaveFocus();
    expect(vi.mocked(getVideoSummary).mock.calls.every(([, signal]) => signal?.aborted)).toBe(true);
  });

  it.each(['视频', '文字', '弹窗内空白处'] as const)('从%s按住鼠标并拖到遮罩时保留弹窗', async (source) => {
    const { dialog } = openSummary();
    const sentence = await within(dialog).findByText('视频片段一');
    const sources = {
      视频: within(dialog).getByLabelText(video.title),
      文字: sentence,
      弹窗内空白处: dialog,
    };
    vi.spyOn(dialog, 'getBoundingClientRect').mockReturnValue(new DOMRect(50, 50, 300, 250));
    const backdrop = { clientX: 20, clientY: 80 };
    fireEvent.mouseDown(sources[source], { clientX: 80, clientY: 80 });
    fireEvent.mouseUp(dialog, backdrop);
    fireEvent.click(dialog, backdrop);
    expect(dialog).toBeVisible();
  });

  it('从遮罩按下后在弹窗内点击时清除按下记录', async () => {
    const { dialog } = openSummary();
    await within(dialog).findByText('视频片段一');
    vi.spyOn(dialog, 'getBoundingClientRect').mockReturnValue(new DOMRect(50, 50, 300, 250));
    const backdrop = { clientX: 20, clientY: 80 };
    const inside = { clientX: 80, clientY: 80 };
    fireEvent.mouseDown(dialog, backdrop);
    fireEvent.mouseUp(dialog, inside);
    fireEvent.click(dialog, inside);
    expect(dialog).toBeVisible();

    fireEvent.click(dialog, backdrop);
    expect(dialog).toBeVisible();
  });

  it('在相邻区间边界更新高亮，只滚动总结列表，并精确跳转播放', async () => {
    const { dialog } = openSummary();
    const player = within(dialog).getByLabelText(video.title) as HTMLVideoElement;
    const first = await within(dialog).findByRole('button', { name: /视频片段一/ });
    const second = within(dialog).getByRole('button', { name: /视频片段二/ });
    const third = within(dialog).getByRole('button', { name: /视频片段三/ });
    const list = within(dialog).getByRole('list', { name: '视频总结句子' });
    expect(first).toHaveAttribute('aria-current', 'true');
    Object.defineProperty(list, 'clientHeight', { value: 100 });
    vi.spyOn(list, 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 10, 100, 100));
    vi.spyOn(second, 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 140, 100, 32));
    vi.spyOn(third, 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 75, 100, 30));

    player.currentTime = 2;
    fireEvent.timeUpdate(player);
    expect(first).not.toHaveAttribute('aria-current');
    expect(second).toHaveAttribute('aria-current', 'true');
    expect(list.scrollTop).toBe(62);
    player.currentTime = 2.5;
    fireEvent.timeUpdate(player);
    expect(list.scrollTop).toBe(62);
    player.currentTime = 3.5;
    fireEvent.timeUpdate(player);
    expect(second).not.toHaveAttribute('aria-current');

    const play = vi.spyOn(player, 'play').mockResolvedValue(undefined);
    fireEvent.click(third);
    expect(player.currentTime).toBe(4.125);
    expect(play).toHaveBeenCalledOnce();
    expect(third).toHaveAttribute('aria-current', 'true');
  });

  it('区间重叠时跟随最近开始的句子，同一时刻保留主动选择', async () => {
    vi.mocked(getVideoSummary).mockResolvedValue({ ...ready, sentences: [
      { text: '概览', startMs: 0, endMs: 6000 },
      { text: '讲解', startMs: 2500, endMs: 4000 },
      { text: '示例', startMs: 2500, endMs: 4000 },
    ] });
    const { dialog } = openSummary();
    const player = within(dialog).getByLabelText(video.title) as HTMLVideoElement;
    vi.spyOn(player, 'play').mockResolvedValue(undefined);
    const details = await within(dialog).findByRole('button', { name: /讲解/ });
    const example = within(dialog).getByRole('button', { name: /示例/ });
    player.currentTime = 3;
    fireEvent.timeUpdate(player);
    expect(details).toHaveAttribute('aria-current', 'true');
    fireEvent.click(example);
    fireEvent.timeUpdate(player);
    expect(example).toHaveAttribute('aria-current', 'true');
    expect(details).not.toHaveAttribute('aria-current');
  });

  it('发起生成后继续轮询，收到总结后停止', async () => {
    vi.useFakeTimers();
    const generating: VideoSummary = { status: 'GENERATING', error: null, sentences: [] };
    vi.mocked(getVideoSummary)
      .mockResolvedValueOnce({ status: 'MISSING', error: null, sentences: [] })
      .mockResolvedValueOnce(generating)
      .mockResolvedValueOnce(ready);
    vi.mocked(regenerateVideoSummary).mockResolvedValue(generating);
    render(<ModalExample />);
    await act(async () => { fireEvent.click(screen.getByRole('button', { name: '打开视频总结' })); });
    await act(async () => { fireEvent.click(screen.getByRole('button', { name: '生成总结' })); });
    expect(regenerateVideoSummary).toHaveBeenCalledWith(5, expect.any(AbortSignal));
    expect(screen.getByRole('status')).toHaveTextContent('总结生成中');
    await act(async () => { await vi.advanceTimersByTimeAsync(2000); });
    expect(screen.getByText('视频片段一')).toBeVisible();
    await act(async () => { await vi.advanceTimersByTimeAsync(2000); });
    expect(getVideoSummary).toHaveBeenCalledTimes(3);
  });

  it('总结弹窗无本地缓存时服务端播放出错立即提示失败，有本地缓存时先平滑回退服务端流', async () => {
    const { dialog } = openSummary();
    const playerWithoutLocal = within(dialog).getByLabelText(video.title) as HTMLVideoElement;
    expect(playerWithoutLocal).toHaveAttribute('src', '/api/materials/5/content');
    fireEvent.error(playerWithoutLocal);
    expect(within(dialog).getByRole('alert')).toHaveTextContent('视频加载失败。');
    fireEvent.click(within(dialog).getByRole('button', { name: '关闭视频总结' }));

    const originalCreate = URL.createObjectURL;
    const originalRevoke = URL.revokeObjectURL;
    Object.defineProperty(URL, 'createObjectURL', {
      configurable: true,
      writable: true,
      value: vi.fn(() => 'blob:summary-local-5'),
    });
    Object.defineProperty(URL, 'revokeObjectURL', {
      configurable: true,
      writable: true,
      value: vi.fn(),
    });
    try {
      registerLocalVideo(5, new File(['mp4'], '课堂录像.mp4', { type: 'video/mp4' }));
      fireEvent.click(screen.getByRole('button', { name: '打开视频总结' }));
      const nextDialog = screen.getByRole('dialog', { name: '视频总结' });
      const playerWithLocal = within(nextDialog).getByLabelText(video.title) as HTMLVideoElement;
      expect(playerWithLocal).toHaveAttribute('src', 'blob:summary-local-5');

      const sentence = await within(nextDialog).findByRole('button', { name: /视频片段三/ });
      const play = vi.spyOn(playerWithLocal, 'play').mockResolvedValue(undefined);
      fireEvent.click(sentence);
      expect(playerWithLocal.currentTime).toBe(4.125);
      expect(play).toHaveBeenCalledOnce();

      fireEvent.error(playerWithLocal);
      expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:summary-local-5');
      expect(getLocalVideoUrl(5)).toBeNull();
      expect(playerWithLocal).toHaveAttribute('src', '/api/materials/5/content');
      expect(within(nextDialog).queryByRole('alert')).toBeNull();

      fireEvent.error(playerWithLocal);
      expect(within(nextDialog).getByRole('alert')).toHaveTextContent('视频加载失败。');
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
