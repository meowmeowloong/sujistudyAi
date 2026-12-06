import { fireEvent, render, screen, within } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import LandingPage from './LandingPage';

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

  it('本地版在材料库示例下方展示学在吉大导入说明', () => {
    render(<LandingPage onLogin={vi.fn()} onEnter={vi.fn()} deployMode="local" />);

    const importNote = screen.getByRole('region', { name: '本地版可从学在吉大导入' });
    expect(importNote).toBeVisible();
    expect(within(importNote).getByText('可直接导入课程与录播，无需手动下载上传。')).toBeVisible();
    expect(importNote.previousElementSibling).toBe(screen.getByRole('region', { name: '材料库示例' }));
    expect(importNote.nextElementSibling).toBe(screen.getByRole('complementary', { name: '浮动侧栏' }));
  });

  it.each([undefined, 'cloud'] as const)('部署模式为 %s 时不展示学在吉大导入说明', (deployMode) => {
    render(<LandingPage onLogin={vi.fn()} onEnter={vi.fn()} deployMode={deployMode} />);

    expect(screen.queryByText(/学在吉大/)).not.toBeInTheDocument();
    expect(screen.getByRole('region', { name: '材料库示例' }).nextElementSibling)
      .toBe(screen.getByRole('complementary', { name: '浮动侧栏' }));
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
