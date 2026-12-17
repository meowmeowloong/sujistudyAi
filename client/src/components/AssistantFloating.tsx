import { useId, useLayoutEffect, useRef, useState } from 'react';
import type { PointerEvent } from 'react';
import { Maximize2, MessageCircle, X } from 'lucide-react';
import AssistantPanel from '../AssistantPanel';
import { assistantPath, followLink } from '../lib/assistantLinks';
import type { AssistantBinding, AssistantState } from '../lib/useAssistant';

type Bounds = { left: number; top: number; width: number; height: number };
type Gesture = { pointer: number; x: number; y: number; bounds: Bounds; resizing: boolean };

const compactQuery = '(max-width: 899px)';
const inset = 12;
const snapDistance = 20;

function clamp(value: number, min: number, max: number) {
  return Math.min(Math.max(value, min), max);
}

function fit(bounds: Bounds, snap = false, resizing = false): Bounds {
  const availableWidth = Math.max(0, window.innerWidth - inset * 2);
  const availableHeight = Math.max(0, window.innerHeight - inset * 2);
  const rightLimit = resizing ? Math.max(0, window.innerWidth - bounds.left - inset) : availableWidth;
  const bottomLimit = resizing ? Math.max(0, window.innerHeight - bounds.top - inset) : availableHeight;
  const width = clamp(bounds.width, Math.min(320, rightLimit), rightLimit);
  const height = clamp(bounds.height, Math.min(310, bottomLimit), bottomLimit);
  const keepVisible = (value: number, end: number) => {
    const visible = clamp(value, inset, end);
    if (snap && visible - inset <= snapDistance) return inset;
    if (snap && end - visible <= snapDistance) return end;
    return visible;
  };
  return {
    left: keepVisible(bounds.left, Math.max(inset, window.innerWidth - width - inset)),
    top: keepVisible(bounds.top, Math.max(inset, window.innerHeight - height - inset)),
    width,
    height,
  };
}

export default function AssistantFloating({
  assistant, open, showTrigger, contextTitle, note, focusKey, onOpen, onClose, onSelect, onNavigate,
}: {
  assistant: AssistantState;
  open: boolean;
  showTrigger: boolean;
  contextTitle: string | null;
  note?: AssistantBinding;
  focusKey: number;
  onOpen: (trigger: HTMLElement) => void;
  onClose: (restoreFocus: boolean) => void;
  onSelect: (sessionId: string) => void;
  onNavigate: (href: string) => void;
}) {
  const id = useId();
  const headingId = useId();
  const dialog = useRef<HTMLDialogElement>(null);
  const gesture = useRef<Gesture | null>(null);
  const [compact, setCompact] = useState(() => window.matchMedia(compactQuery).matches);
  const [bounds, setBounds] = useState<Bounds | null>(null);

  useLayoutEffect(() => {
    const media = window.matchMedia(compactQuery);
    const updateMode = () => {
      gesture.current = null;
      setCompact(media.matches);
    };
    const resize = () => setBounds((current) => current && fit(current));
    media.addEventListener('change', updateMode);
    window.addEventListener('resize', resize);
    return () => {
      media.removeEventListener('change', updateMode);
      window.removeEventListener('resize', resize);
    };
  }, []);

  useLayoutEffect(() => {
    const panel = dialog.current;
    if (!open || !panel) return;
    if (compact) panel.showModal();
    else panel.show();
    return () => { if (panel.open) panel.close(); };
  }, [compact, open]);

  useLayoutEffect(() => {
    if (open) dialog.current?.querySelector<HTMLElement>('textarea')?.focus({ preventScroll: true });
  }, [compact, focusKey, open]);

  function begin(event: PointerEvent<HTMLElement>, resizing: boolean) {
    if (compact || !dialog.current || event.button !== 0 || gesture.current) return;
    if (!resizing && (event.target as Element).closest('button, a')) return;
    event.preventDefault();
    event.currentTarget.setPointerCapture?.(event.pointerId);
    const { left, top, width, height } = dialog.current.getBoundingClientRect();
    gesture.current = { pointer: event.pointerId, x: event.clientX, y: event.clientY, resizing,
      bounds: { left, top, width, height } };
  }

  function update(event: PointerEvent<HTMLElement>, finish = false) {
    const initial = gesture.current;
    if (!initial || event.pointerId !== initial.pointer) return;
    const dx = event.clientX - initial.x;
    const dy = event.clientY - initial.y;
    const next = initial.resizing
      ? { ...initial.bounds, width: initial.bounds.width + dx, height: initial.bounds.height + dy }
      : { ...initial.bounds, left: initial.bounds.left + dx, top: initial.bounds.top + dy };
    if (dx || dy || !finish) setBounds(fit(next, finish && !initial.resizing, initial.resizing));
    if (finish) gesture.current = null;
  }

  function dismiss() {
    if (dialog.current?.open) dialog.current.close();
    onClose(true);
  }

  const pointerHandlers = {
    onPointerMove: (event: PointerEvent<HTMLElement>) => update(event),
    onPointerUp: (event: PointerEvent<HTMLElement>) => update(event, true),
    onLostPointerCapture: () => { gesture.current = null; },
  };

  return <>
    {showTrigger && <button className="assistant-launcher glass" type="button" aria-label="打开 AI 助手"
      title="AI 助手" aria-haspopup="dialog" aria-controls={id} aria-expanded={open}
      onClick={(event) => open ? dismiss() : onOpen(event.currentTarget)}>
      <MessageCircle aria-hidden="true" size={22} />
    </button>}
    <dialog ref={dialog} id={id} aria-labelledby={headingId} className="assistant-panel glass"
      style={!compact && bounds ? bounds : undefined}
      onKeyDown={(event) => {
        if (event.key === 'Escape' && !event.defaultPrevented && !event.nativeEvent.isComposing) {
          event.preventDefault();
          dismiss();
        }
      }}
      onCancel={(event) => { event.preventDefault(); dismiss(); }}>
      {open && <AssistantPanel assistant={assistant} headingId={headingId} contextTitle={contextTitle} note={note}
        onSelect={onSelect} onNavigate={onNavigate}
        headerPointerHandlers={{ ...pointerHandlers, onPointerDown: (event) => begin(event, false) }}
        headerActions={<>
          <a className="assistant-icon-action" href={assistantPath(assistant.active.sessionId)}
            aria-label="展开整页" title="展开整页" onClick={(event) => followLink(event, onNavigate)}>
            <Maximize2 aria-hidden="true" size={17} />
          </a>
          <button className="assistant-icon-action" type="button" aria-label="关闭 AI 助手" title="关闭 AI 助手"
            onClick={dismiss}><X aria-hidden="true" size={19} /></button>
        </>} />}
      {open && !compact && <div className="assistant-resize" aria-hidden="true" {...pointerHandlers}
        onPointerDown={(event) => begin(event, true)} />}
    </dialog>
  </>;
}
