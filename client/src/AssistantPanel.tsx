import { Check, Copy, MessageCircle, Send, Square, X } from 'lucide-react';
import { useCallback, useEffect, useId, useLayoutEffect, useRef, useState } from 'react';
import type { KeyboardEvent, RefObject } from 'react';
import { ApiError, askAssistantStream, deleteAssistantSession, getAssistantSession, getKnowledge, listAssistantSessions } from './api';
import type { AssistantReply, AssistantSessionDetail, AssistantSessionSummary, KnowledgeView } from './api';
import { GlassSelect } from './components/GlassSelect';
import RichText from './components/RichText';
import { useToast } from './components/Toast';
import { copyText } from './lib/clipboard';

type Exchange = { question?: string; reply?: AssistantReply };
type DraftRequest = { text: string };
type PendingRequest = { controller: AbortController; draft: string };
type CopyResult = { exchange: Exchange; success: boolean };
type ActiveSession = { sessionId: string; exchanges: Exchange[] | null };
type SessionHistory = {
  sessions: AssistantSessionSummary[];
  activeSession: ActiveSession | null;
  restoreLatest: boolean;
  draft: string;
  error: string;
};

const quickPrompts = ['帮我梳理这份笔记的重点。', '哪些概念最容易混淆？', '给我一道题检验复习效果。'];

function restoreExchanges(detail: AssistantSessionDetail): Exchange[] {
  const exchanges: Exchange[] = [];
  for (const { role, content, citations } of detail.messages) {
    if (role === 'user') {
      exchanges.push({ question: content });
    } else if (role === 'assistant') {
      const reply = { sessionId: detail.sessionId, answer: content, citations: citations ?? [] };
      const previous = exchanges.at(-1);
      if (previous?.question !== undefined && !previous.reply) previous.reply = reply;
      else exchanges.push({ reply });
    }
  }
  return exchanges;
}

function AssistantKnowledge({ transcript }: { transcript: RefObject<HTMLDivElement> }) {
  const headingId = useId();
  const previousScrollLimit = useRef<number | null>(null);
  const [knowledge, setKnowledge] = useState<KnowledgeView | null>(null);

  useEffect(() => {
    const controller = new AbortController();
    void getKnowledge(controller.signal).then((result) => {
      if (controller.signal.aborted) return;
      const log = transcript.current;
      previousScrollLimit.current = log ? log.scrollHeight - log.clientHeight : null;
      setKnowledge(result);
    }).catch(() => {
      // Leave the progress section hidden if it cannot be loaded.
    });
    return () => controller.abort();
  }, [transcript]);

  useLayoutEffect(() => {
    const log = transcript.current;
    const limit = previousScrollLimit.current;
    if (knowledge && log && limit !== null && log.scrollTop >= limit - 1) {
      log.scrollTop = log.scrollHeight;
    }
  }, [knowledge, transcript]);

  if (!knowledge) return null;
  const weakPoints = knowledge.weakPoints.slice(0, 3);

  return <section className="assistant-knowledge" aria-labelledby={headingId} tabIndex={0}>
    <h3 id={headingId}>近 {knowledge.windowDays} 天学习进度</h3>
    {knowledge.totalAnswers === 0 ? <p className="muted">还没有模拟作答记录</p> : <>
      <p>作答 {knowledge.totalAnswers} 题，正确率 {Math.round(knowledge.accuracy * 100)}%</p>
      {weakPoints.length > 0 && <>
        <h4>薄弱点</h4>
        <ul className="assistant-weak-points" role="list">
          {weakPoints.map(({ pointName, accuracy }) => <li key={pointName}>
            <span>{pointName}</span>
            <span className="muted">正确率 {Math.round(accuracy * 100)}%</span>
          </li>)}
        </ul>
      </>}
    </>}
  </section>;
}

type AssistantPanelProps = {
  runId: string;
  available: boolean;
  draftRequest: DraftRequest | null;
  onCitation: (pointId: number) => void;
};

export default function AssistantPanel(props: AssistantPanelProps) {
  return <AssistantDrawer key={props.runId} {...props} />;
}

function AssistantDrawer({ runId, available, draftRequest, onCitation }: AssistantPanelProps) {
  const panelId = useId();
  const headingId = useId();
  const inputId = useId();
  const toast = useToast();
  const trigger = useRef<HTMLButtonElement>(null);
  const opener = useRef<HTMLElement | null>(null);
  const dialog = useRef<HTMLDialogElement>(null);
  const transcript = useRef<HTMLDivElement>(null);
  const followTranscript = useRef(true);
  const input = useRef<HTMLTextAreaElement>(null);
  const newSessionButton = useRef<HTMLButtonElement>(null);
  const deleteButton = useRef<HTMLButtonElement>(null);
  const cancelDeleteButton = useRef<HTMLButtonElement>(null);
  const request = useRef<PendingRequest | null>(null);
  const listRequest = useRef<AbortController | null>(null);
  const detailRequest = useRef<AbortController | null>(null);
  const deleteRequest = useRef<string | null>(null);
  const initializedSessions = useRef(false);
  const handledDraft = useRef<DraftRequest | null>(null);
  const focusDraft = useRef(false);
  const [open, setOpen] = useState(false);
  const [{ sessions, activeSession, draft, error }, setHistory] = useState<SessionHistory>({
    sessions: [], activeSession: null, restoreLatest: true, draft: '', error: '',
  });
  const [loadingSessions, setLoadingSessions] = useState(false);
  const [confirmingDelete, setConfirmingDelete] = useState<string | null>(null);
  const [deletingSession, setDeletingSession] = useState<string | null>(null);
  const [pendingQuestion, setPendingQuestion] = useState('');
  const [streamingAnswer, setStreamingAnswer] = useState('');
  const [stoppedNotice, setStoppedNotice] = useState(false);
  const [copyResult, setCopyResult] = useState<CopyResult | null>(null);
  const visible = available && open;
  const activeSessionId = activeSession?.sessionId;
  const exchanges = activeSession?.exchanges;
  const sessionToLoad = exchanges === null ? activeSession : null;
  const loadingMessages = sessionToLoad !== null;
  const isConfirmingDelete = confirmingDelete === activeSessionId;
  const sendingBlocked = !!pendingQuestion || loadingMessages || deletingSession === activeSessionId;

  const abortAnswer = useCallback(() => {
    const pending = request.current;
    request.current = null;
    pending?.controller.abort();
    return pending;
  }, []);

  const abortRequests = useCallback(() => {
    const pending = abortAnswer();
    listRequest.current?.abort();
    listRequest.current = null;
    detailRequest.current?.abort();
    detailRequest.current = null;
    return pending;
  }, [abortAnswer]);

  const cancelRequests = useCallback((restoreDraft: boolean) => {
    const pending = abortRequests();
    followTranscript.current = true;
    setLoadingSessions(false);
    setPendingQuestion('');
    setStreamingAnswer('');
    setStoppedNotice(false);
    if (restoreDraft && pending) {
      setHistory((current) => ({ ...current, draft: current.draft || pending.draft }));
    }
  }, [abortRequests]);

  const loadSessions = useCallback(async () => {
    if (initializedSessions.current || listRequest.current) return;
    const controller = new AbortController();
    listRequest.current = controller;
    setLoadingSessions(true);
    try {
      const result = await listAssistantSessions(runId, controller.signal);
      if (controller.signal.aborted || !Array.isArray(result)) return;
      const questionPending = request.current !== null;
      const first = result[0];
      setHistory((current) => {
        // 本地提问可能已完成，保留本地会话的顺序和消息数。
        const localIds = new Set(current.sessions.map(({ sessionId }) => sessionId));
        return {
          ...current,
          sessions: [...current.sessions, ...result.filter(({ sessionId }) => !localIds.has(sessionId))],
          activeSession: first && current.restoreLatest && !current.activeSession && !questionPending
            ? { sessionId: first.sessionId, exchanges: null }
            : current.activeSession,
          restoreLatest: false,
        };
      });
    } catch {
      // 历史列表加载失败时仍可提问。
    } finally {
      if (listRequest.current === controller) {
        initializedSessions.current = true;
        listRequest.current = null;
        setLoadingSessions(false);
      }
    }
  }, [runId]);

  useEffect(() => {
    if (visible) void loadSessions();
  }, [visible, loadSessions]);

  useLayoutEffect(() => {
    if (!visible || !sessionToLoad) return;
    followTranscript.current = true;
    const controller = new AbortController();
    detailRequest.current = controller;
    async function loadMessages(selected: ActiveSession) {
      try {
        const detail = await getAssistantSession(runId, selected.sessionId, controller.signal);
        if (controller.signal.aborted) return;
        const restored = restoreExchanges(detail);
        setHistory((current) => current.activeSession === selected ? {
          ...current,
          sessions: current.sessions.map((session) => session.sessionId === selected.sessionId
            ? { ...session, messageCount: detail.messages.length }
            : session),
          activeSession: { ...selected, exchanges: restored },
        } : current);
      } catch (cause) {
        if (controller.signal.aborted) return;
        setHistory((current) => current.activeSession === selected ? {
          ...current,
          activeSession: null,
          error: cause instanceof ApiError ? cause.message : '没有读取到会话，请重试。',
        } : current);
      }
    }
    void loadMessages(sessionToLoad);
    return () => {
      controller.abort();
      if (detailRequest.current === controller) detailRequest.current = null;
    };
  }, [runId, sessionToLoad, visible]);

  useLayoutEffect(() => {
    const pageHide = () => cancelRequests(true);
    const pageShow = (event: PageTransitionEvent) => {
      if (!event.persisted || !dialog.current?.open) return;
      void loadSessions();
      setHistory((current) => current.activeSession?.exchanges === null
        ? { ...current, activeSession: { ...current.activeSession } }
        : current);
    };
    window.addEventListener('pagehide', pageHide);
    window.addEventListener('pageshow', pageShow);
    return () => {
      window.removeEventListener('pagehide', pageHide);
      window.removeEventListener('pageshow', pageShow);
      abortRequests();
      deleteRequest.current = null;
    };
  }, [abortRequests, cancelRequests, loadSessions]);

  useLayoutEffect(() => {
    if (!available) {
      cancelRequests(true);
      setOpen(false);
      setConfirmingDelete(null);
      focusDraft.current = false;
      return;
    }
    if (!draftRequest || draftRequest === handledDraft.current) return;
    handledDraft.current = draftRequest;
    const active = document.activeElement;
    if (active instanceof HTMLElement && active !== document.body && !dialog.current?.contains(active)) {
      opener.current = active;
    }
    setHistory((current) => ({ ...current, draft: draftRequest.text, error: '' }));
    setOpen(true);
    if (dialog.current?.open) input.current?.focus({ preventScroll: true });
    else focusDraft.current = true;
  }, [available, cancelRequests, draftRequest]);

  useLayoutEffect(() => {
    const drawer = dialog.current;
    if (!visible || !drawer) return;

    const compact = window.matchMedia('(max-width: 899px)');
    const showDrawer = () => {
      if (drawer.open) drawer.close();
      if (compact.matches) drawer.showModal();
      else drawer.show();
      if (!compact.matches || focusDraft.current) input.current?.focus({ preventScroll: true });
      focusDraft.current = false;
    };
    showDrawer();
    compact.addEventListener('change', showDrawer);
    return () => {
      compact.removeEventListener('change', showDrawer);
      if (drawer.open) drawer.close();
    };
  }, [visible]);

  useLayoutEffect(() => {
    const log = transcript.current;
    if (visible && log && followTranscript.current) log.scrollTop = log.scrollHeight;
  }, [visible, exchanges, pendingQuestion, streamingAnswer]);

  useLayoutEffect(() => {
    if (visible && isConfirmingDelete) cancelDeleteButton.current?.focus({ preventScroll: true });
  }, [isConfirmingDelete, visible]);

  useEffect(() => {
    if (!copyResult) return;
    const timer = window.setTimeout(() => setCopyResult(null), 2500);
    return () => window.clearTimeout(timer);
  }, [copyResult]);

  function trackTranscriptScroll() {
    const log = transcript.current;
    if (log) followTranscript.current = log.scrollHeight - log.clientHeight - log.scrollTop <= 48;
  }

  function close(restoreFocus: boolean) {
    cancelRequests(true);
    setConfirmingDelete(null);
    dialog.current?.close();
    setOpen(false);
    if (restoreFocus) {
      const target = opener.current?.isConnected ? opener.current : trigger.current;
      target?.focus({ preventScroll: true });
    }
  }

  function selectSession(sessionId?: string) {
    if (sessionId && deleteRequest.current === sessionId) return;
    cancelRequests(false);
    setHistory((current) => ({
      ...current,
      activeSession: sessionId ? { sessionId, exchanges: null } : null,
      restoreLatest: false,
      draft: '',
      error: '',
    }));
    setConfirmingDelete(null);
    setCopyResult(null);
    void loadSessions();
  }

  async function confirmDelete(sessionId: string) {
    if (deleteRequest.current || request.current || loadingMessages) return;
    deleteRequest.current = sessionId;
    setDeletingSession(sessionId);
    newSessionButton.current?.focus({ preventScroll: true });
    try {
      await deleteAssistantSession(runId, sessionId);
      if (deleteRequest.current !== sessionId) return;
      const pendingList = listRequest.current;
      if (pendingList) {
        pendingList.abort();
        listRequest.current = null;
        setLoadingSessions(false);
      }
      const historyPending = !initializedSessions.current;
      setHistory((current) => {
        const remaining = current.sessions.filter((session) => session.sessionId !== sessionId);
        if (current.activeSession?.sessionId !== sessionId) return { ...current, sessions: remaining };
        const index = current.sessions.findIndex((session) => session.sessionId === sessionId);
        const next = remaining[index] ?? remaining.at(-1);
        return {
          sessions: remaining,
          activeSession: next ? { sessionId: next.sessionId, exchanges: null } : null,
          restoreLatest: !next && historyPending,
          draft: '',
          error: '',
        };
      });
      setConfirmingDelete((current) => current === sessionId ? null : current);
      if (pendingList && dialog.current?.open) void loadSessions();
      toast('已删除对话', 'success');
    } catch (cause) {
      if (deleteRequest.current === sessionId) {
        toast(cause instanceof ApiError ? cause.message : '没有删除会话，请重试。', 'error');
      }
    } finally {
      if (deleteRequest.current === sessionId) {
        deleteRequest.current = null;
        setDeletingSession(null);
      }
    }
  }

  function stop() {
    const pending = abortAnswer();
    if (!pending) return;
    setPendingQuestion('');
    setStreamingAnswer('');
    setStoppedNotice(true);
    setHistory((current) => ({ ...current, draft: current.draft || pending.draft }));
    input.current?.focus({ preventScroll: true });
  }

  async function send(message: string) {
    const question = message.trim();
    if (!question || request.current || !visible || sendingBlocked) return;
    const sessionId = activeSessionId ?? exchanges?.at(-1)?.reply?.sessionId;
    const controller = new AbortController();
    const pending = { controller, draft: message };
    request.current = pending;
    const log = transcript.current;
    if (log) log.scrollTop = log.scrollHeight;
    followTranscript.current = true;
    setPendingQuestion(question);
    setStreamingAnswer('');
    setStoppedNotice(false);
    setHistory((current) => ({
      ...current, activeSession: sessionId ? current.activeSession : null, restoreLatest: false, draft: '', error: '',
    }));
    input.current?.focus({ preventScroll: true });
    try {
      const reply = await askAssistantStream(runId, question, sessionId, {
        onDelta: (text) => {
          if (request.current !== pending) return;
          trackTranscriptScroll();
          setStreamingAnswer((answer) => answer + text);
        },
      }, controller.signal);
      if (request.current !== pending) return;
      trackTranscriptScroll();
      const now = new Date().toISOString();
      const title = Array.from(question.replace(/\p{White_Space}+/gu, ' ').trim()).slice(0, 40).join('') || '新对话';
      setHistory((current) => {
        const existing = current.sessions.find((session) => session.sessionId === reply.sessionId);
        const updated: AssistantSessionSummary = {
          sessionId: reply.sessionId,
          title: existing?.title ?? title,
          messageCount: sessionId === reply.sessionId ? (existing?.messageCount ?? 0) + 2 : 2,
          createdAt: existing?.createdAt ?? now,
          updatedAt: now,
        };
        return {
          ...current,
          sessions: [updated, ...current.sessions.filter((session) => session.sessionId !== reply.sessionId)],
          activeSession: { sessionId: reply.sessionId, exchanges: [...(current.activeSession?.exchanges ?? []), { question, reply }] },
        };
      });
    } catch (cause) {
      if (request.current === pending) {
        setHistory((current) => ({
          ...current,
          error: cause instanceof ApiError ? cause.message : '没有收到回答，请重试。',
          draft: current.draft || message,
        }));
      }
    } finally {
      if (request.current === pending) {
        request.current = null;
        setPendingQuestion('');
        setStreamingAnswer('');
      }
    }
  }

  function handleInputKey(event: KeyboardEvent<HTMLTextAreaElement>) {
    if (event.key !== 'Enter' || event.shiftKey || event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229) return;
    event.preventDefault();
    if (!event.repeat) void send(draft);
  }

  async function copyAnswer(exchange: Exchange, answer: string) {
    try {
      await copyText(answer);
      setCopyResult({ exchange, success: true });
      toast('已复制回答', 'success');
    } catch {
      setCopyResult({ exchange, success: false });
      toast('复制回答失败，请手动复制。', 'error');
    }
  }

  if (!available) return null;

  return <>
    <button type="button" ref={trigger} aria-expanded={open} aria-controls={panelId}
      aria-haspopup="dialog" onClick={() => {
        opener.current = trigger.current;
        if (open) close(true);
        else setOpen(true);
      }}><MessageCircle aria-hidden="true" /> AI 助手</button>
    <dialog className="assistant-panel" ref={dialog} id={panelId} aria-labelledby={headingId}
      onKeyDown={(event) => {
        if (event.key === 'Escape' && !event.nativeEvent.isComposing) {
          event.preventDefault();
          close(true);
        }
      }}
      onCancel={(event) => { event.preventDefault(); close(true); }}>
      <header className="assistant-heading">
        <h2 id={headingId}>AI 助手</h2>
        <button type="button" aria-label="关闭 AI 助手" title="关闭 AI 助手" onClick={() => close(true)}>
          <X aria-hidden="true" />
        </button>
      </header>
      <div className="assistant-sessions" role="group" aria-label="会话管理">
        {sessions.length > 0 && (
          <GlassSelect
            aria-label="历史会话"
            value={activeSessionId ?? ''}
            placeholder="选择历史会话"
            options={sessions.map(({ sessionId, title, messageCount }) => ({
              value: sessionId,
              label: `${title}（${messageCount} 条消息）`,
              disabled: deletingSession === sessionId,
            }))}
            onChange={(value) => selectSession(value)}
          />
        )}
        <div className="assistant-session-actions">
          <button type="button" ref={newSessionButton} onClick={() => selectSession()}>新对话</button>
          {activeSessionId && <button type="button" className="assistant-delete" ref={deleteButton}
            disabled={deletingSession !== null || loadingMessages || !!pendingQuestion} onClick={() => {
              if (isConfirmingDelete) void confirmDelete(activeSessionId);
              else setConfirmingDelete(activeSessionId);
            }}>{isConfirmingDelete ? '确认删除' : '删除会话'}</button>}
          {isConfirmingDelete && deletingSession === null && <button type="button" ref={cancelDeleteButton} onClick={() => {
            setConfirmingDelete(null);
            deleteButton.current?.focus({ preventScroll: true });
          }}>取消</button>}
        </div>
        {loadingSessions && <p className="assistant-session-status muted" role="status">正在加载历史会话…</p>}
        {deletingSession && <p className="assistant-session-status muted" role="status">正在删除会话…</p>}
      </div>
      <div className="assistant-body">
        {visible && <AssistantKnowledge transcript={transcript} />}
        <div className="assistant-transcript" ref={transcript} role="log" aria-label="对话" tabIndex={0}
          onScroll={trackTranscriptScroll}>
          {loadingMessages && <p className="muted assistant-status" role="status">正在加载对话…</p>}
          {!exchanges?.length && !loadingMessages && !pendingQuestion && <div className="assistant-prompts" role="group" aria-label="快捷提问">
            {quickPrompts.map((question) => <button type="button" key={question} disabled={sendingBlocked}
              onClick={() => void send(question)}>
              {question}
            </button>)}
          </div>}
          <ol className="assistant-messages">
            {exchanges?.map((exchange, index) => {
              const { question, reply } = exchange;
              const copied = copyResult?.exchange === exchange ? copyResult : null;
              return <li className="assistant-turn" key={index}>
                {question !== undefined && <p className="assistant-question preserve">{question}</p>}
                {reply && <div className="assistant-answer">
                  <RichText text={reply.answer} />
                  {reply.citations.length > 0 && <ul className="assistant-citations" aria-label="引用考点">
                    {reply.citations.map(({ pointId, evidenceId, pointName, snippet }) => <li key={`${pointId}:${evidenceId}`}>
                      <button type="button" title={snippet ?? undefined} onClick={() => {
                        close(false);
                        onCitation(pointId);
                      }}>{pointName}</button>
                    </li>)}
                  </ul>}
                  <button type="button" className="assistant-copy" onClick={(event) => {
                    event.currentTarget.focus({ preventScroll: true });
                    void copyAnswer(exchange, reply.answer);
                  }}>
                    {copied?.success ? <Check aria-hidden="true" /> : <Copy aria-hidden="true" />}
                    <span aria-live="polite">{copied ? copied.success ? '已复制回答' : '复制失败，重试' : '复制回答'}</span>
                  </button>
                </div>}
              </li>;
            })}
            {pendingQuestion && <li className="assistant-turn">
              <p className="assistant-question preserve">{pendingQuestion}</p>
              <div className="assistant-answer assistant-streaming">
                <RichText text={streamingAnswer} />
              </div>
            </li>}
          </ol>
        </div>
      </div>
      <form className="assistant-form" onSubmit={(event) => { event.preventDefault(); void send(draft); }}>
        {pendingQuestion && <p className="muted assistant-status" role="status">正在回答…</p>}
        {stoppedNotice && <p className="muted assistant-status" role="status">已停止生成</p>}
        {error && <p className="error" role="alert">{error}</p>}
        <label htmlFor={inputId}>问题</label>
        <div className="assistant-input">
          <textarea id={inputId} ref={input} rows={2} value={draft}
            placeholder={pendingQuestion ? undefined : '例如：TCP 和 UDP 的区别'} onKeyDown={handleInputKey}
            readOnly={!!pendingQuestion} onChange={(event) => {
              const text = event.target.value;
              setHistory((current) => ({ ...current, draft: text }));
            }} />
          {pendingQuestion
            ? <button type="button" className="assistant-stop" onClick={stop}>
              <Square aria-hidden="true" /> 停止生成
            </button>
            : <button type="submit" className="primary" disabled={sendingBlocked || !draft.trim()}>
              <Send aria-hidden="true" /> 发送
            </button>}
        </div>
      </form>
    </dialog>
  </>;
}
