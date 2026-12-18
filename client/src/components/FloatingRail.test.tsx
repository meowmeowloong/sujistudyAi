import { act, fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import FloatingRail from './FloatingRail';

function railProps() {
  return { view: 'materials' as const, onSelectView: vi.fn(), onOpenSettings: vi.fn(), onLogout: vi.fn() };
}

function navigation() {
  return screen.getByRole('navigation', { name: '工作区' });
}

function lockButton() {
  return within(navigation()).getByRole('button', { name: '锁定侧栏' });
}

describe('浮动侧栏', () => {
  afterEach(() => { vi.useRealTimers(); });

  it('默认收起，点击锁定后保持展开，再次点击收起', () => {
    render(<FloatingRail {...railProps()} />);
    const rail = navigation();
    const toggle = lockButton();
    expect(rail).toHaveAttribute('data-open', 'false');
    expect(rail).toHaveAttribute('aria-expanded', 'false');
    expect(toggle).toHaveAttribute('aria-pressed', 'false');

    fireEvent.click(toggle);
    expect(toggle).toHaveAttribute('aria-pressed', 'true');
    expect(rail).toHaveAttribute('aria-expanded', 'true');
    fireEvent.mouseLeave(rail);
    expect(rail).toHaveAttribute('data-open', 'true');

    fireEvent.click(toggle);
    expect(toggle).toHaveAttribute('aria-pressed', 'false');
    expect(toggle).toHaveAttribute('aria-expanded', 'false');
    expect(rail).toHaveAttribute('data-open', 'false');
    expect(toggle).toHaveFocus();
  });

  it('移入立即展开，离开 140 毫秒收起，提前移回时取消收起', () => {
    vi.useFakeTimers();
    const { unmount } = render(<FloatingRail {...railProps()} />);
    const rail = navigation();
    fireEvent.mouseEnter(rail);
    expect(rail).toHaveAttribute('data-open', 'true');

    fireEvent.mouseLeave(rail);
    act(() => { vi.advanceTimersByTime(139); });
    expect(rail).toHaveAttribute('data-open', 'true');
    fireEvent.mouseEnter(rail);
    act(() => { vi.advanceTimersByTime(140); });
    expect(rail).toHaveAttribute('data-open', 'true');

    fireEvent.mouseLeave(rail);
    act(() => { vi.advanceTimersByTime(140); });
    expect(rail).toHaveAttribute('data-open', 'false');

    fireEvent.mouseEnter(rail);
    fireEvent.mouseLeave(rail);
    unmount();
    expect(vi.getTimerCount()).toBe(0);
  });

  it('焦点进入时展开，键盘在侧栏内移动时保持展开，离开时收起', () => {
    vi.useFakeTimers();
    render(<><FloatingRail {...railProps()} /><button type="button">正文操作</button></>);
    const rail = navigation();
    act(() => lockButton().focus());
    expect(rail).toHaveAttribute('data-open', 'true');

    const notes = within(rail).getByRole('button', { name: '复习笔记' });
    act(() => notes.focus());
    fireEvent.mouseLeave(rail);
    act(() => { vi.advanceTimersByTime(140); });
    expect(rail).toHaveAttribute('data-open', 'true');
    expect(notes).toHaveFocus();

    act(() => screen.getByRole('button', { name: '正文操作' }).focus());
    expect(rail).toHaveAttribute('data-open', 'false');
  });

  it('指针点击导航后离开时延时收起，并将焦点移回锁定按钮', ({ onTestFinished }) => {
    vi.useFakeTimers();
    render(<FloatingRail {...railProps()} />);
    const rail = navigation();
    const notes = within(rail).getByRole('button', { name: '复习笔记' });
    const originalMatches = notes.matches.bind(notes);
    const matches = vi.spyOn(notes, 'matches').mockImplementation((selector) =>
      selector === ':focus-visible' ? false : originalMatches(selector));
    onTestFinished(() => { matches.mockRestore(); });

    fireEvent.mouseEnter(rail);
    act(() => notes.focus());
    fireEvent.click(notes);
    fireEvent.mouseLeave(rail);
    act(() => { vi.advanceTimersByTime(140); });
    expect(rail).toHaveAttribute('data-open', 'false');
    expect(lockButton()).toHaveFocus();
  });

  it('紧凑侧栏等到指针点按才展开，键盘聚焦仍立即展开', ({ onTestFinished }) => {
    const originalMatchMedia = window.matchMedia;
    const matchMedia = vi.spyOn(window, 'matchMedia').mockImplementation((query) => ({
      ...originalMatchMedia(query), matches: query.includes('(max-width: 1100px)'),
    }));
    onTestFinished(() => { matchMedia.mockRestore(); });
    render(<><FloatingRail {...railProps()} /><button type="button">正文操作</button></>);
    const rail = navigation();
    const toggle = lockButton();
    let keyboardFocus = false;
    const originalMatches = toggle.matches.bind(toggle);
    const matches = vi.spyOn(toggle, 'matches').mockImplementation((selector) =>
      selector === ':focus-visible' ? keyboardFocus : originalMatches(selector));
    onTestFinished(() => { matches.mockRestore(); });

    fireEvent.mouseEnter(rail);
    fireEvent.mouseDown(toggle);
    act(() => toggle.focus());
    expect(rail).toHaveAttribute('data-open', 'false');
    fireEvent.mouseUp(toggle);
    fireEvent.click(toggle);
    expect(rail).toHaveAttribute('data-open', 'true');
    expect(toggle).toHaveAttribute('aria-pressed', 'true');
    fireEvent.click(toggle);
    expect(rail).toHaveAttribute('data-open', 'false');

    act(() => screen.getByRole('button', { name: '正文操作' }).focus());
    keyboardFocus = true;
    act(() => toggle.focus());
    expect(rail).toHaveAttribute('data-open', 'true');
    expect(toggle).toHaveAttribute('aria-pressed', 'false');
  });

  it('Escape 解锁并收起，侧栏内的焦点回到锁定按钮', () => {
    render(<FloatingRail {...railProps()} />);
    const rail = navigation();
    const toggle = lockButton();
    fireEvent.click(toggle);
    const notes = within(rail).getByRole('button', { name: '复习笔记' });
    act(() => notes.focus());

    fireEvent.keyDown(notes, { key: 'Escape' });

    expect(toggle).toHaveFocus();
    expect(toggle).toHaveAttribute('aria-pressed', 'false');
    expect(rail).toHaveAttribute('data-open', 'false');
  });

  it('在正文按 Escape 不移动焦点，打开的对话框可自行处理 Escape', () => {
    render(<>
      <FloatingRail {...railProps()} />
      <button type="button">正文操作</button>
      <dialog open><button type="button">对话框操作</button></dialog>
    </>);
    fireEvent.click(lockButton());
    const dialogAction = screen.getByRole('button', { name: '对话框操作' });
    act(() => dialogAction.focus());
    fireEvent.keyDown(dialogAction, { key: 'Escape' });
    expect(dialogAction).toHaveFocus();
    expect(navigation()).toHaveAttribute('data-open', 'true');

    const outside = screen.getByRole('button', { name: '正文操作' });
    act(() => outside.focus());
    fireEvent.keyDown(outside, { key: 'Escape' });
    expect(outside).toHaveFocus();
    expect(navigation()).toHaveAttribute('data-open', 'false');
  });

  it('选择材料库和复习笔记，标明当前页面及各自计数', () => {
    const props = railProps();
    const { rerender } = render(<FloatingRail {...props} materialCount={12} noteCount={3} />);
    const rail = within(navigation());
    const materials = rail.getByRole('button', { name: '材料库' });
    const notes = rail.getByRole('button', { name: '复习笔记' });
    expect(materials).toHaveAttribute('aria-current', 'page');
    expect(materials).toHaveAccessibleDescription('12');
    expect(notes).toHaveAccessibleDescription('3');

    fireEvent.click(materials);
    fireEvent.click(notes);
    expect(props.onSelectView.mock.calls).toEqual([['materials'], ['notes']]);
    rerender(<FloatingRail {...props} view="notes" />);
    expect(notes).toHaveAttribute('aria-current', 'page');
    expect(materials).not.toHaveAttribute('aria-current');
  });

  it('只向管理员显示管理入口并反映管理页状态', () => {
    const props = railProps();
    const onToggleAdmin = vi.fn();
    const { rerender } = render(<FloatingRail {...props} isAdmin={false} onToggleAdmin={onToggleAdmin} />);
    const rail = within(navigation());
    expect(rail.queryByRole('button', { name: '管理后台（侧栏）' })).toBeNull();

    rerender(<FloatingRail {...props} isAdmin adminOpen onToggleAdmin={onToggleAdmin} />);
    const admin = rail.getByRole('button', { name: '管理后台（侧栏）' });
    expect(admin).toHaveAttribute('aria-pressed', 'true');
    expect(rail.getByRole('button', { name: '材料库' })).not.toHaveAttribute('aria-current');
    fireEvent.click(admin);
    expect(onToggleAdmin).toHaveBeenCalledOnce();
  });

  it('设置和退出登录按钮调用相应操作', () => {
    const props = railProps();
    render(<FloatingRail {...props} />);
    const rail = within(navigation());
    fireEvent.click(rail.getByRole('button', { name: '设置' }));
    fireEvent.click(rail.getByRole('button', { name: '退出登录' }));
    expect(props.onOpenSettings).toHaveBeenCalledOnce();
    expect(props.onLogout).toHaveBeenCalledOnce();
  });

  it('AI 助手对话历史放在二级菜单中，离开侧栏收起后不会在下次悬停时顶开主菜单', () => {
    vi.useFakeTimers();
    render(<FloatingRail {...railProps()} assistant={{
      sessions: [{ sessionId: 's-1', title: 'TCP 拥塞控制', runId: 'run-1', runTitle: '计网复习', messageCount: 2, createdAt: '', updatedAt: '' }],
      activeId: null,
      loading: false,
      creating: false,
      onSelect: vi.fn(),
      onNew: vi.fn(),
    }} />);
    const rail = navigation();
    const assistantBtn = within(rail).getByRole('button', { name: 'AI 助手' });
    fireEvent.mouseEnter(rail);
    fireEvent.click(assistantBtn);
    const submenu = within(rail).getByRole('region', { name: '对话历史' });
    expect(submenu).toBeVisible();
    expect(submenu).toHaveClass('rail-assistant');

    fireEvent.mouseLeave(rail);
    act(() => { vi.advanceTimersByTime(140); });
    expect(rail).toHaveAttribute('data-open', 'false');

    fireEvent.mouseEnter(rail);
    expect(rail).toHaveAttribute('data-open', 'true');
    expect(assistantBtn).toHaveAttribute('aria-expanded', 'false');
    expect(submenu).not.toBeVisible();
  });
});
