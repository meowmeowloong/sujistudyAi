import { fireEvent, render, screen, within } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import LandingPage from './LandingPage';

beforeEach(() => {
  localStorage.clear();
  // 介绍页底栏会取一次星数，固定返回零值，避免测试访问真实网络。
  vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({ stargazers_count: 0 }), {
    status: 200,
    headers: { 'Content-Type': 'application/json' },
  })));
});

describe('LandingPage', () => {
  it('展示主标题和三条功能说明', () => {
    render(<LandingPage onLogin={vi.fn()} onEnter={vi.fn()} />);

    expect(screen.getByRole('heading', { level: 1, name: '把一学期的材料变成能追问的笔记' })).toBeVisible();
    expect(screen.getByRole('heading', { name: '材料进来就会自己读完' })).toBeVisible();
    expect(screen.getByRole('heading', { name: '笔记每条都能回溯到原处' })).toBeVisible();
    expect(screen.getByRole('heading', { name: '追问只回答这批材料里的东西' })).toBeVisible();
  });

  it('展示一条处理中、两条已就绪的示例材料', () => {
    render(<LandingPage onLogin={vi.fn()} onEnter={vi.fn()} />);

    const preview = within(screen.getByRole('region', { name: '材料库示例' }));
    expect(preview.getAllByRole('listitem')).toHaveLength(3);
    expect(preview.getByText('处理中')).toBeVisible();
    expect(preview.getAllByText('已就绪')).toHaveLength(2);
  });

  it('云端模式在材料库示例下方展示学在吉大导入说明', () => {
    render(<LandingPage onLogin={vi.fn()} onEnter={vi.fn()} deployMode="cloud" />);

    const importNote = screen.getByRole('region', { name: '本地版可从学在吉大导入' });
    expect(importNote).toBeVisible();
    expect(within(importNote).getByText('可直接导入课程与录播，无需手动下载上传。')).toBeVisible();
    expect(importNote.previousElementSibling).toBe(screen.getByRole('region', { name: '材料库示例' }));
    expect(importNote.nextElementSibling).toBe(screen.getByRole('complementary', { name: '浮动侧栏' }));
  });

  it.each([undefined, 'local'] as const)('部署模式为 %s 时不展示学在吉大导入说明', (deployMode) => {
    render(<LandingPage onLogin={vi.fn()} onEnter={vi.fn()} deployMode={deployMode} />);

    expect(screen.queryByText(/学在吉大/)).not.toBeInTheDocument();
    expect(screen.getByRole('region', { name: '材料库示例' }).nextElementSibling)
      .toBe(screen.getByRole('complementary', { name: '浮动侧栏' }));
  });

  it('云端模式展示演示站说明与 GitHub 链接，仅配置备案号时展示备案信息，本地模式均不展示', () => {
    const { unmount } = render(<LandingPage onLogin={vi.fn()} onEnter={vi.fn()} deployMode="cloud" />);

    const notice = screen.getByRole('region', { name: '演示站说明' });
    expect(notice).toBeVisible();
    expect(within(notice).getByText(/仅作演示体验/)).toBeVisible();
    expect(within(notice).getByText(/不限额、不限期的 API Key/)).toBeVisible();
    expect(screen.queryByLabelText('网站备案信息')).not.toBeInTheDocument();

    const link = screen.getByRole('link', { name: /在 GitHub 上查看源码/ });
    expect(link).toHaveAttribute('href', 'https://github.com/meowmeowloong/sujistudyAi');
    expect(link).toHaveAttribute('target', '_blank');

    const noticeLink = within(notice).getByRole('link', { name: '在 GitHub 上打开仓库' });
    expect(noticeLink).toHaveAttribute('href', 'https://github.com/meowmeowloong/sujistudyAi');
    expect(noticeLink).toHaveAttribute('target', '_blank');

    unmount();
    const withIcp = render(
      <LandingPage onLogin={vi.fn()} onEnter={vi.fn()} deployMode="cloud" icpNumber="京ICP备00000000号-1" />,
    );
    const icpLink = screen.getByRole('link', { name: '京ICP备00000000号-1' });
    expect(icpLink).toHaveAttribute('href', 'https://beian.miit.gov.cn/');
    expect(icpLink).toBeVisible();
    withIcp.unmount();

    render(<LandingPage onLogin={vi.fn()} onEnter={vi.fn()} deployMode="local" icpNumber="京ICP备00000000号-1" />);
    expect(screen.queryByRole('region', { name: '演示站说明' })).not.toBeInTheDocument();
    expect(screen.queryByLabelText('网站备案信息')).not.toBeInTheDocument();
    expect(screen.getByRole('link', { name: /在 GitHub 上查看源码/ })).toBeVisible();
  });

  it('顶栏展示 GitHub 官方标志入口，指向仓库', () => {
    render(<LandingPage onLogin={vi.fn()} onEnter={vi.fn()} />);

    const badge = screen.getByRole('link', { name: /GitHub 仓库/ });
    expect(badge).toHaveAttribute('href', 'https://github.com/meowmeowloong/sujistudyAi');
    expect(badge).toHaveAttribute('target', '_blank');
    expect(badge.querySelector('svg')).toHaveAttribute('viewBox', '0 0 16 16');
    expect(badge).toHaveTextContent('Star');
  });

  it('点击顶部登录时调用登录回调并交出触发按钮', () => {
    const onLogin = vi.fn();
    render(<LandingPage onLogin={onLogin} onEnter={vi.fn()} />);

    const button = screen.getByRole('button', { name: '登录' });
    fireEvent.click(button);

    expect(onLogin).toHaveBeenCalledOnce();
    expect(onLogin.mock.calls[0][0]).toBe(button);
  });

  it.each(['上传第一份材料', '看看材料库'])('点击「%s」时调用进入回调并交出触发按钮', (name) => {
    const onEnter = vi.fn();
    render(<LandingPage onLogin={vi.fn()} onEnter={onEnter} />);

    const button = screen.getByRole('button', { name });
    fireEvent.click(button);

    expect(onEnter).toHaveBeenCalledOnce();
    expect(onEnter.mock.calls[0][0]).toBe(button);
  });
});
