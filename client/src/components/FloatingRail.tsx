import { useCallback, useEffect, useId, useRef, useState } from 'react';
import type { FocusEvent, MouseEvent } from 'react';
import { BookOpen, ChevronRight, LibraryBig, LogOut, MessageCircle, PanelLeft, Plus, Settings2, Shield } from 'lucide-react';
import type { AssistantSessionSummary } from '../api';
import { assistantPath, followLink } from '../lib/assistantLinks';

export type RailView = 'materials' | 'notes' | 'assistant';

type Props = {
  view: RailView;
  onSelectView: (view: RailView) => void;
  materialCount?: number;
  noteCount?: number;
  isAdmin?: boolean;
  adminOpen?: boolean;
  onToggleAdmin?: () => void;
  keepOpen?: boolean;
  assistant?: {
    sessions: AssistantSessionSummary[];
    activeId: string | null;
    loading: boolean;
    creating: boolean;
    onSelect: (sessionId: string, anchor: HTMLAnchorElement) => void;
    onNew: (trigger: HTMLButtonElement) => void;
  };
  onOpenSettings: (event: MouseEvent<HTMLButtonElement>) => void;
  onLogout: () => void;
};

const clickToOpen = '(max-width: 1100px), (any-hover: none)';

export default function FloatingRail({ view, onSelectView, materialCount, noteCount, isAdmin, adminOpen,
  onToggleAdmin, keepOpen, assistant, onOpenSettings, onLogout }: Props) {
  const id = useId();
  const rail = useRef<HTMLElement>(null);
  const toggle = useRef<HTMLButtonElement>(null);
  const closeTimer = useRef<number | null>(null);
  const submenuTimer = useRef<number | null>(null);
  const [mode, setMode] = useState<'closed' | 'open' | 'pinned'>('closed');
  const [assistantExpanded, setAssistantExpanded] = useState(false);
  const open = mode !== 'closed' || !!keepOpen;
  const pinned = mode === 'pinned';

  const cancelClose = useCallback(() => {
    if (closeTimer.current === null) return;
    window.clearTimeout(closeTimer.current);
    closeTimer.current = null;
  }, []);

  const cancelSubmenuClose = useCallback(() => {
    if (submenuTimer.current === null) return;
    window.clearTimeout(submenuTimer.current);
    submenuTimer.current = null;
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
      cancelSubmenuClose();
      setAssistantExpanded(false);
      setMode('closed');
    }

    document.addEventListener('keydown', handleEscape);
    return () => {
      document.removeEventListener('keydown', handleEscape);
      cancelClose();
      cancelSubmenuClose();
    };
  }, [cancelClose, cancelSubmenuClose]);

  function expand() {
    cancelClose();
    setMode((current) => current === 'closed' ? 'open' : current);
  }

  function close() {
    cancelClose();
    cancelSubmenuClose();
    setAssistantExpanded(false);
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
    {assistant && <div className="rail-assistant-anchor"
      onMouseEnter={() => {
        if (!open || window.matchMedia(clickToOpen).matches) return;
        cancelSubmenuClose();
        setAssistantExpanded(true);
      }}
      onMouseLeave={() => {
        if (window.matchMedia(clickToOpen).matches) return;
        cancelSubmenuClose();
        submenuTimer.current = window.setTimeout(() => {
          submenuTimer.current = null;
          setAssistantExpanded(false);
        }, 120);
      }}>
      <button type="button" aria-label="AI 助手" title="AI 助手" aria-controls={`${id}-assistant`}
        aria-expanded={open && assistantExpanded} aria-current={!adminOpen && view === 'assistant' ? 'page' : undefined}
        onClick={() => {
          expand();
          cancelSubmenuClose();
          setAssistantExpanded((current) => !current);
          if (!assistantExpanded) onSelectView('assistant');
        }}>
        <MessageCircle size={18} aria-hidden="true" />
        <span className="rail-label">AI 助手</span>
        <ChevronRight size={14} aria-hidden="true" className="rail-submenu-arrow" />
      </button>
      <div id={`${id}-assistant`} className="rail-assistant glass" role="region" aria-label="对话历史"
        hidden={!open || !assistantExpanded}>
        <button type="button" className="rail-new-session" disabled={assistant.creating}
          onClick={(event) => assistant.onNew(event.currentTarget)}>
          <Plus size={15} aria-hidden="true" />新建会话
        </button>
        {assistant.loading && <p className="muted" role="status">正在读取会话…</p>}
        {assistant.sessions.length > 0 && <ul className="rail-sessions" aria-label="最近会话">
          {assistant.sessions.map(({ sessionId, title, runId, runTitle }) => <li key={sessionId}>
            <a href={assistantPath(sessionId)} aria-current={assistant.activeId === sessionId ? 'true' : undefined}
              onClick={(event) => {
                const anchor = event.currentTarget;
                followLink(event, () => assistant.onSelect(sessionId, anchor));
              }}>
              <span>{title}</span>
              <small>{runId ? runTitle || '复习笔记' : '通用助手'}</small>
            </a>
          </li>)}
        </ul>}
      </div>
    </div>}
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
