import { ArrowUpRight, Check, Copy, GitBranch, Send, Square } from 'lucide-react';
import { useEffect, useId, useLayoutEffect, useRef, useState } from 'react';
import type { HTMLAttributes, KeyboardEvent, ReactNode, RefObject } from 'react';
import { getKnowledge } from './api';
import type { AssistantToolEvent, KnowledgeView } from './api';
import { GlassSelect } from './components/GlassSelect';
import RichText from './components/RichText';
import { useToast } from './components/Toast';
import { followLink, studyPath, toolResultLink } from './lib/assistantLinks';
import { copyText } from './lib/clipboard';
import type { AssistantBinding, AssistantState } from './lib/useAssistant';

const notePrompts = ['帮我梳理这份笔记的重点。', '哪些概念最容易混淆？', '给我一道题检验复习效果。'];
const generalPrompts = ['我最近有哪些薄弱点？', '请帮我规划接下来的复习。'];
const toolStatus: Record<AssistantToolEvent['status'], string> = {
  running: '进行中', completed: '已完成', failed: '失败',
};

const toolLabels: Record<string, string> = {
  search_material_evidence: '检索材料证据',
  get_weak_points: '查询薄弱考点',
  generate_mock_paper: '生成模拟卷',
  grade_mock_attempt: '批改作答',
  reorganize_note_outline: '整理笔记目录',
  supplement_uncertain_points: '补充待确定考点',
};

function ToolCards({ tools, onNavigate }: { tools: AssistantToolEvent[]; onNavigate: (href: string) => void }) {
  if (!tools.length) return null;
  return <ul className="assistant-tools" aria-label="工具调用">
    {tools.map((tool) => {
      const result = toolResultLink(tool);
      const name = toolLabels[tool.name] ?? '助手工具';
      const hasDetail = Boolean(tool.summary && tool.summary.trim());
      return <li className="assistant-tool glass" key={tool.callId} data-status={tool.status}>
        {hasDetail ? (
          <details className="assistant-tool-details" open={tool.status === 'failed'}>
            <summary className="assistant-tool-heading assistant-tool-summary">
              <strong>{name}</strong><span role="status">{toolStatus[tool.status]}</span>
            </summary>
            <p className="assistant-tool-detail">{tool.summary}</p>
          </details>
        ) : (
          <div className="assistant-tool-heading">
            <strong>{name}</strong><span role="status">{toolStatus[tool.status]}</span>
          </div>
        )}
        {result && <a href={result.href} className="assistant-result-link"
          onClick={(event) => followLink(event, onNavigate)}>
          {result.label}<ArrowUpRight size={14} aria-hidden="true" />
        </a>}
      </li>;
    })}
  </ul>;
}

function AssistantKnowledge({ transcript, gradeCall }: { transcript: RefObject<HTMLDivElement>; gradeCall?: string }) {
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
    }).catch(() => {});
    return () => controller.abort();
  }, [gradeCall, transcript]);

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
  assistant: AssistantState;
  headingId: string;
  contextTitle: string | null;
  note?: AssistantBinding;
  fullPage?: boolean;
  headerActions: ReactNode;
  headerPointerHandlers?: HTMLAttributes<HTMLElement>;
  onSelect: (sessionId: string) => void;
  onNavigate: (href: string) => void;
};

export default function AssistantPanel({
  assistant, headingId, contextTitle, note, fullPage, headerActions, headerPointerHandlers, onSelect, onNavigate,
}: AssistantPanelProps) {
  const inputId = useId();
  const toast = useToast();
  const transcript = useRef<HTMLDivElement>(null);
  const followTranscript = useRef(true);
  const input = useRef<HTMLTextAreaElement>(null);
  const newSession = useRef<HTMLButtonElement>(null);
  const deleteButton = useRef<HTMLButtonElement>(null);
  const cancelDelete = useRef<HTMLButtonElement>(null);
  const [confirmingDelete, setConfirmingDelete] = useState<string | null>(null);
  const [copyResult, setCopyResult] = useState<{ index: number; success: boolean } | null>(null);
  const { sessions, active, live, stopped, draft, error, loadingSessions, creating, deleting, branching } = assistant;
  const { sessionId, runId, exchanges, failed } = active;
  const loadingMessages = exchanges === null;
  const confirming = !!sessionId && confirmingDelete === sessionId;
  const sendingBlocked = !!live || loadingMessages || !!deleting || creating || failed;

  useLayoutEffect(() => {
    followTranscript.current = true;
    setCopyResult(null);
    setConfirmingDelete(null);
  }, [sessionId]);

  useLayoutEffect(() => {
    const log = transcript.current;
    if (log && followTranscript.current) log.scrollTop = log.scrollHeight;
  }, [sessionId, exchanges, live]);

  useLayoutEffect(() => {
    if (confirming) cancelDelete.current?.focus({ preventScroll: true });
  }, [confirming]);

  useEffect(() => {
    if (!copyResult) return;
    const timer = window.setTimeout(() => setCopyResult(null), 2500);
    return () => window.clearTimeout(timer);
  }, [copyResult]);

  function send(message: string) {
    if (sendingBlocked || !message.trim()) return;
    followTranscript.current = true;
    void assistant.send(message);
    input.current?.focus({ preventScroll: true });
  }

  function handleInputKey(event: KeyboardEvent<HTMLTextAreaElement>) {
    if (event.key !== 'Enter' || event.shiftKey || event.nativeEvent.isComposing || event.nativeEvent.keyCode === 229) return;
    event.preventDefault();
    if (!event.repeat) send(draft);
  }

  async function copyAnswer(index: number, answer: string) {
    try {
      await copyText(answer);
      setCopyResult({ index, success: true });
      toast('已复制回答', 'success');
    } catch {
      setCopyResult({ index, success: false });
      toast('复制回答失败，请手动复制。', 'error');
    }
  }

  const displayedTools = [...(exchanges?.flatMap(({ reply, tools }) => reply?.tools ?? tools ?? []) ?? []), ...(live?.tools ?? [])];
  const completedGrade = displayedTools.reverse().find(({ name, status }) => name === 'grade_mock_attempt' && status === 'completed');
  const Heading = fullPage ? 'h1' : 'h2';

  return <>
    <header className="assistant-heading" {...headerPointerHandlers}>
      <div className="assistant-heading-title">
        <Heading id={headingId} tabIndex={fullPage ? -1 : undefined}>AI 助手</Heading>
        <div className="assistant-context-row">
          <p className="assistant-context" title={contextTitle ?? undefined}>{contextTitle || '通用助手'}</p>
          {active.parentSessionId && <span className="assistant-branch-badge">分支子对话</span>}
        </div>
      </div>
      <div className="assistant-heading-actions">{headerActions}</div>
    </header>
    <div className="assistant-sessions" role="group" aria-label="会话管理">
      {sessions.length > 0 && <GlassSelect
        aria-label="历史会话"
        value={sessionId ?? ''}
        placeholder="选择历史会话"
        options={sessions.map((session) => ({
          value: session.sessionId,
          label: `${session.parentSessionId ? '↳ 分支子对话 · ' : ''}${session.title}（${session.messageCount} 条消息）`,
          disabled: deleting === session.sessionId,
        }))}
        onChange={onSelect}
      />}
      <div className="assistant-session-actions">
        <button type="button" ref={newSession} disabled={creating || !!deleting}
          onClick={() => void assistant.startNew()}>新对话</button>
        {note && <button type="button" disabled={creating || !!deleting}
          onClick={() => void assistant.startNew(note)}>新建笔记对话</button>}
        {sessionId && <button type="button" className="assistant-delete" ref={deleteButton}
          disabled={!!deleting || loadingMessages || !!live || creating} onClick={() => {
            if (confirming) {
              newSession.current?.focus({ preventScroll: true });
              void assistant.remove(sessionId);
            } else setConfirmingDelete(sessionId);
          }}>{confirming ? '确认删除' : '删除会话'}</button>}
        {confirming && !deleting && <button type="button" ref={cancelDelete} onClick={() => {
          setConfirmingDelete(null);
          deleteButton.current?.focus({ preventScroll: true });
        }}>取消</button>}
      </div>
      {loadingSessions && <p className="assistant-session-status muted" role="status">正在加载历史会话…</p>}
      {creating && <p className="assistant-session-status muted" role="status">正在创建会话…</p>}
      {deleting && <p className="assistant-session-status muted" role="status">正在删除会话…</p>}
    </div>
    <div className="assistant-body">
      <AssistantKnowledge transcript={transcript} gradeCall={completedGrade?.callId} />
      <div className="assistant-transcript" ref={transcript} role="log" aria-label="对话" tabIndex={0}
        onScroll={() => {
          const log = transcript.current;
          if (log) followTranscript.current = log.scrollHeight - log.clientHeight - log.scrollTop <= 48;
        }}>
        {loadingMessages && <p className="muted assistant-status" role="status">正在加载对话…</p>}
        {!exchanges?.length && !loadingMessages && !live && !failed && <div className="assistant-prompts" role="group" aria-label="快捷提问">
          {(runId ? notePrompts : generalPrompts).map((question) => <button type="button" key={question}
            disabled={sendingBlocked} onClick={() => send(question)}>
            {question}
          </button>)}
        </div>}
        <ol className="assistant-messages">
          {exchanges?.map(({ question, reply, tools }, index) => {
            const copied = copyResult?.index === index ? copyResult : null;
            const branchMessageId = reply?.messageId ?? null;
            return <li className="assistant-turn" key={index}>
              {question !== undefined && <p className="assistant-question preserve">{question}</p>}
              {(reply || tools?.length) ? <div className="assistant-answer">
                {reply?.answer && <RichText text={reply.answer} />}
                <ToolCards tools={reply?.tools ?? tools ?? []} onNavigate={onNavigate} />
                {runId && !!reply?.citations.length && <ul className="assistant-citations" aria-label="引用考点">
                  {reply.citations.map(({ pointId, evidenceId, pointName, snippet }) => <li key={`${pointId}:${evidenceId}`}>
                    <a href={studyPath(runId, { pointId })} title={snippet ?? undefined}
                      onClick={(event) => followLink(event, onNavigate)}>{pointName}</a>
                  </li>)}
                </ul>}
                {reply?.answer && <div className="assistant-turn-actions">
                  <button type="button" className="assistant-copy" onClick={(event) => {
                    event.currentTarget.focus({ preventScroll: true });
                    void copyAnswer(index, reply.answer);
                  }}>
                    {copied?.success ? <Check aria-hidden="true" /> : <Copy aria-hidden="true" />}
                    <span aria-live="polite">{copied ? copied.success ? '已复制回答' : '复制失败，重试' : '复制回答'}</span>
                  </button>
                  {branchMessageId != null && <button type="button" className="assistant-branch"
                    disabled={!!live || creating || !!branching || !!deleting}
                    title={`从第 ${index + 1} 轮分支对话`}
                    onClick={(event) => {
                      event.currentTarget.focus({ preventScroll: true });
                      void assistant.branchFromMessage(branchMessageId);
                    }}>
                    <GitBranch aria-hidden="true" />
                    <span>从这里分支对话</span>
                  </button>}
                </div>}
              </div> : null}
            </li>;
          })}
          {live && <li className="assistant-turn">
            <p className="assistant-question preserve">{live.question}</p>
            <div className="assistant-answer assistant-streaming">
              {live.answer && <RichText text={live.answer} />}
              <ToolCards tools={live.tools} onNavigate={onNavigate} />
            </div>
          </li>}
        </ol>
      </div>
    </div>
    <form className="assistant-form" onSubmit={(event) => { event.preventDefault(); send(draft); }}>
      {live && <p className="muted assistant-status" role="status">正在回答…</p>}
      {stopped && <p className="muted assistant-status" role="status">已停止生成</p>}
      {error && <p className="error" role="alert">{error}</p>}
      <label htmlFor={inputId}>问题</label>
      <div className="assistant-input">
        <textarea id={inputId} ref={input} rows={2} value={draft}
          placeholder={live ? undefined : '例如：TCP 和 UDP 的区别'} onKeyDown={handleInputKey}
          readOnly={!!live} onChange={(event) => assistant.updateDraft(event.target.value)} />
        {live
          ? <button type="button" className="assistant-stop" onClick={() => {
            assistant.stop();
            input.current?.focus({ preventScroll: true });
          }}><Square aria-hidden="true" /> 停止生成</button>
          : <button type="submit" className="primary" disabled={sendingBlocked || !draft.trim()}>
            <Send aria-hidden="true" /> 发送
          </button>}
      </div>
    </form>
  </>;
}
