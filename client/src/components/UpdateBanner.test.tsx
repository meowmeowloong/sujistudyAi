import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { UpdateCheckResult } from '../api';
import ModelSettings from './ModelSettings';
import UpdateBanner, { safeReleaseUrl } from './UpdateBanner';

const updateAvailable: UpdateCheckResult = {
  currentVersion: '1.0.19',
  latestVersion: '1.0.20',
  hasUpdate: true,
  status: 'UPDATE_AVAILABLE',
  releaseUrl: 'https://github.com/meowmeowloong/sujistudyAi/releases/tag/v1.0.20',
  installerUrl: 'https://github.com/meowmeowloong/sujistudyAi/releases/download/v1.0.20/Setup.exe',
  portableUrl: 'https://github.com/meowmeowloong/sujistudyAi/releases/download/v1.0.20/Portable.zip',
  publishedAt: '2026-12-26T00:00:00Z',
  releaseNotes: '新增更新检测',
  checkedAt: '2026-12-26T01:00:00Z',
  message: '发现新版本 v1.0.20',
};

const fetchMock = vi.fn<typeof fetch>();

function reply(body: unknown) {
  return new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } });
}

beforeEach(() => {
  fetchMock.mockReset();
  vi.stubGlobal('fetch', fetchMock);
});

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('更新检测提示与设置入口', () => {
  it('桌面端显示安装包、便携版和更新日志链接，Web 端显示发布说明链接', () => {
    const onDismiss = vi.fn();
    const { rerender } = render(<UpdateBanner update={updateAvailable} deployMode="desktop" onDismiss={onDismiss} />);
    expect(screen.getByRole('link', { name: '下载安装包' })).toHaveAttribute('href', updateAvailable.installerUrl);
    expect(screen.getByRole('link', { name: '便携版' })).toHaveAttribute('href', updateAvailable.portableUrl);
    expect(screen.getByRole('link', { name: '更新日志' })).toHaveAttribute('href', updateAvailable.releaseUrl);
    fireEvent.click(screen.getByRole('button', { name: '忽略新版本提示' }));
    expect(onDismiss).toHaveBeenCalledTimes(1);

    rerender(<UpdateBanner update={updateAvailable} deployMode="cloud" onDismiss={onDismiss} />);
    expect(screen.getByRole('link', { name: '查看新版本' })).toHaveAttribute('href', updateAvailable.releaseUrl);
    expect(screen.queryByRole('link', { name: '便携版' })).not.toBeInTheDocument();
  });

  it('过滤非 http/https 的危险链接', () => {
    expect(safeReleaseUrl('javascript:alert(1)')).toBeNull();
    expect(safeReleaseUrl('https://github.com/meowmeowloong/sujistudyAi/releases')).toBe(
      'https://github.com/meowmeowloong/sujistudyAi/releases',
    );
  });

  it('模型设置中可手动触发强制检查更新并展示结果', async () => {
    const onUpdateInfoChange = vi.fn();
    fetchMock
      .mockResolvedValueOnce(reply({
        configured: false, baseUrl: null, model: null, keyMask: null,
        slots: {
          chat: { configured: false, baseUrl: null, model: null, keyMask: null },
          asr: { configured: false, baseUrl: null, model: null, keyMask: null },
          ocr: { configured: false, baseUrl: null, model: null, keyMask: null },
          embedding: { configured: false, baseUrl: null, model: null, keyMask: null },
        },
      }))
      .mockResolvedValueOnce(reply(updateAvailable));

    render(<ModelSettings open deployMode="cloud" quotaLimit={20}
      onDismiss={() => {}} onUpdateInfoChange={onUpdateInfoChange} />);

    fireEvent.click(screen.getByRole('button', { name: '检查更新' }));
    await waitFor(() => {
      expect(onUpdateInfoChange).toHaveBeenCalledWith(updateAvailable);
    });
    expect(fetchMock).toHaveBeenLastCalledWith('/api/setup/update-check?force=true', expect.any(Object));
    expect(screen.getByText(/当前版本 v1\.0\.19/)).toBeInTheDocument();
    expect(screen.getByRole('link', { name: '查看更新日志' })).toHaveAttribute('href', updateAvailable.releaseUrl);
  });
});
