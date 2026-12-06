import { useCallback, useEffect, useId, useRef, useState } from 'react';
import type { FocusEvent, MouseEvent } from 'react';
import { BookOpen, LibraryBig, LogOut, PanelLeft, Settings2, Shield } from 'lucide-react';

export type RailView = 'materials' | 'notes';

type Props = {
  view: RailView;
  onSelectView: (view: RailView) => void;
  materialCount?: number;
  noteCount?: number;
  isAdmin?: boolean;
  adminOpen?: boolean;
  onToggleAdmin?: () => void;
  keepOpen?: boolean;
  onOpenSettings: (event: MouseEvent<HTMLButtonElement>) => void;
  onLogout: () => void;
};

const clickToOpen = '(max-width: 1100px), (any-hover: none)';

export default function FloatingRail({ view, onSelectView, materialCount, noteCount, isAdmin, adminOpen,
  onToggleAdmin, keepOpen, onOpenSettings, onLogout }: Props) {
  const id = useId();
  const rail = useRef<HTMLElement>(null);
  const toggle = useRef<HTMLButtonElement>(null);
  const closeTimer = useRef<number | null>(null);
  const [mode, setMode] = useState<'closed' | 'open' | 'pinned'>('closed');
  const open = mode !== 'closed' || !!keepOpen;
  const pinned = mode === 'pinned';

  const cancelClose = useCallback(() => {
    if (closeTimer.current === null) return;
    window.clearTimeout(closeTimer.current);
    closeTimer.current = null;
  }, []);

  useEffect(() => {
    function handleEscape(event: KeyboardEvent) {
      const nav = rail.current;
      if (event.key !== 'Escape' || event.defaultPrevented || event.isComposing || nav?.dataset.open !== 'true') return;
      const focused = document.activeElement;
      if (focused?.closest('dialog[open]') || (event.target instanceof Element && event.target.closest('dialog[open]'))) return;
      if (nav.contains(focused)) {
        event.preventDefault();
        toggle.current?.focus({ preventScroll: true });
      }
      cancelClose();
      setMode('closed');
    }

    document.addEventListener('keydown', handleEscape);
    return () => {
      document.removeEventListener('keydown', handleEscape);
      cancelClose();
    };
  }, [cancelClose]);

  function expand() {
    cancelClose();
    setMode((current) => current === 'closed' ? 'open' : current);
  }

  function close() {
    cancelClose();
    setMode((current) => current === 'pinned' ? current : 'closed');
  }

  function handleMouseLeave() {
    cancelClose();
    if (pinned || !open) return;
    closeTimer.current = window.setTimeout(() => {
      closeTimer.current = null;
      const focused = document.activeElement;
      if (rail.current?.contains(focused)) {
        if (focused?.matches(':focus-visible')) return;
        toggle.current?.focus({ preventScroll: true });
      }
      close();
    }, 140);
  }

  function handleFocus(event: FocusEvent<HTMLElement>) {
    // 紧凑侧栏先完成指针点击，避免展开时移动被点击的按钮。
    if (!open && event.target === toggle.current && window.matchMedia(clickToOpen).matches &&
      !event.target.matches(':focus-visible')) return;
    expand();
  }

  return <nav ref={rail} className="floating-rail glass" data-open={open} aria-expanded={open} aria-label="工作区"
    onMouseEnter={() => { if (open || !window.matchMedia(clickToOpen).matches) expand(); }} onMouseLeave={handleMouseLeave}
    onFocus={handleFocus} onBlur={(event) => { if (!event.currentTarget.contains(event.relatedTarget)) close(); }}>
    <button ref={toggle} type="button" data-rail-toggle="" aria-label="锁定侧栏" aria-pressed={pinned} aria-expanded={open}
      title={pinned ? '取消锁定侧栏' : '锁定侧栏'} onClick={(event) => {
        event.currentTarget.focus({ preventScroll: true });
        cancelClose();
        setMode((current) => current === 'pinned' ? 'closed' : 'pinned');
      }}>
      <PanelLeft size={18} aria-hidden="true" />
      <span className="rail-label">锁定侧栏</span>
    </button>
    <div aria-hidden="true" className="rail-sep" />
    <button type="button" aria-label="材料库" title="材料库" aria-current={!adminOpen && view === 'materials' ? 'page' : undefined}
      aria-describedby={materialCount === undefined ? undefined : `${id}-materials`} onClick={() => onSelectView('materials')}>
      <LibraryBig size={18} aria-hidden="true" />
      <span className="rail-label">材料库</span>
      {materialCount !== undefined && <span id={`${id}-materials`} className="rail-count">{materialCount}</span>}
    </button>
    <button type="button" aria-label="复习笔记" title="复习笔记" aria-current={!adminOpen && view === 'notes' ? 'page' : undefined}
      aria-describedby={noteCount === undefined ? undefined : `${id}-notes`} onClick={() => onSelectView('notes')}>
      <BookOpen size={18} aria-hidden="true" />
      <span className="rail-label">复习笔记</span>
      {noteCount !== undefined && <span id={`${id}-notes`} className="rail-count">{noteCount}</span>}
    </button>
    {isAdmin && <button type="button" title="管理后台" aria-label="管理后台（侧栏）" aria-pressed={!!adminOpen}
      aria-current={adminOpen ? 'page' : undefined} onClick={onToggleAdmin}>
      <Shield size={18} aria-hidden="true" />
      <span className="rail-label">管理后台</span>
    </button>}
    <div aria-hidden="true" className="rail-sep" />
    <button type="button" title="设置" aria-haspopup="dialog" onClick={onOpenSettings}>
      <Settings2 size={18} aria-hidden="true" />
      <span className="rail-label">设置</span>
    </button>
    <button type="button" title="退出登录" onClick={onLogout}>
      <LogOut size={18} aria-hidden="true" />
      <span className="rail-label">退出登录</span>
    </button>
  </nav>;
}
