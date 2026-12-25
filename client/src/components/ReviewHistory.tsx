import { useId, useRef, useState } from 'react';
import { ArrowUpRight, ChevronDown, Copy, History, List, Trash2 } from 'lucide-react';
import { copyText } from '../lib/clipboard';
import type { RecentRun } from '../lib/storage';
import { useToast } from './Toast';

type Props = {
  items: RecentRun[];
  activeId: string | null;
  disabled: boolean;
  compact?: boolean;
  onOpen: (id: string) => void;
  onRemove: (id: string) => void;
  onBackToList?: () => void;
  onOpenHistory?: () => void;
  removableIds?: Set<string>;
};

const dateFormat = new Intl.DateTimeFormat('zh-CN', {
  month: 'long', day: 'numeric', hour: '2-digit', minute: '2-digit', hour12: false,
});

export default function ReviewHistory({
  items, activeId, disabled, compact, onOpen, onRemove, onBackToList, onOpenHistory, removableIds,
}: Props) {
  const titleId = useId();
  const inputId = useId();
  const disclosure = useRef<HTMLDetailsElement>(null);
  const [runIdInput, setRunIdInput] = useState('');
  const notify = useToast();

  function open(id: string) {
    if (disabled) return;
    if (disclosure.current) disclosure.current.open = false;
    setRunIdInput('');
    onOpen(id);
  }

  async function copyCurrent() {
    if (!activeId) return;
    try {
      await copyText(activeId);
      notify('已复制复习笔记编号。', 'success');
    } catch {
      notify('复制失败，请手动复制编号。', 'error');
    }
  }

  const content = <>
    {items.length ? <ul className="history-list" aria-label="最近复习笔记">
      {items.map(({ runId, title, updatedAt }) => <li className="history-row" key={runId}>
        <button type="button" className="history-entry quiet" aria-current={runId === activeId ? 'true' : undefined}
          disabled={disabled} onClick={() => open(runId)}>
          <span><strong>{title}</strong><time dateTime={new Date(updatedAt).toISOString()}>
            {dateFormat.format(updatedAt)}
          </time></span>
          <ArrowUpRight size={15} aria-hidden="true" />
        </button>
        {(!removableIds || removableIds.has(runId)) && <button type="button" className="icon-button quiet" aria-label={`移除「${title}」的本地记录`}
          title="移除本地记录" onClick={() => onRemove(runId)}><Trash2 size={15} aria-hidden="true" /></button>}
      </li>)}
    </ul> : <p className="muted">暂无最近记录。</p>}
    <form className="open-run" onSubmit={(event) => {
      event.preventDefault();
      const id = runIdInput.trim();
      if (id) open(id);
    }}>
      <label htmlFor={inputId}>复习笔记编号</label>
      <div className="form-row">
        <input id={inputId} placeholder="粘贴编号" value={runIdInput}
          onChange={(event) => setRunIdInput(event.target.value)} />
        <button type="submit" disabled={disabled || !runIdInput.trim()}>打开</button>
      </div>
    </form>
  </>;

  if (compact) return <div className="history-tools">
    {onBackToList && <button type="button" className="quiet button-small" disabled={disabled} onClick={onBackToList}>
      <List size={15} aria-hidden="true" />全部笔记
    </button>}
    {activeId && <button type="button" className="quiet button-small" onClick={() => void copyCurrent()}>
      <Copy size={15} aria-hidden="true" />复制编号
    </button>}
    <details className="history-disclosure" ref={disclosure} onToggle={(event) => {
      if (event.currentTarget.open) onOpenHistory?.();
    }}>
      <summary><History size={16} aria-hidden="true" />最近记录<ChevronDown size={13} aria-hidden="true" /></summary>
      <div className="panel history-popover">
        {activeId && <p className="current-run"><code>{activeId}</code></p>}
        {content}
      </div>
    </details>
  </div>;

  return <section className="panel history-panel" aria-labelledby={titleId}>
    <h2 id={titleId}><History size={19} aria-hidden="true" />最近复习笔记</h2>
    {content}
    {activeId && <div className="current-run">
      <code>{activeId}</code>
      <button type="button" className="icon-button quiet" aria-label="复制编号" title="复制编号"
        onClick={() => void copyCurrent()}><Copy size={15} aria-hidden="true" /></button>
    </div>}
  </section>;
}
