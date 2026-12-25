import { useCallback, useEffect, useRef, useState } from 'react';
import {
  ApiError,
  branchConversation,
  createConversation,
  deleteConversation,
  getConversation,
  listConversations,
  streamAssistantChat,
} from '../api';
import type { AssistantReply, AssistantSessionDetail, AssistantSessionSummary, AssistantToolEvent } from '../api';
import { useToast } from '../components/Toast';

export type AssistantBinding = { runId: string; runTitle: string };
type Context = { runId: string | null; runTitle: string | null };
type Exchange = { question?: string; reply?: AssistantReply; tools?: AssistantToolEvent[] };
type Conversation = Context & {
  sessionId: string | null;
  parentSessionId?: string | null;
  branchUpToMsgId?: number | null;
  exchanges: Exchange[] | null;
  failed: boolean;
};
type LiveTurn = { question: string; answer: string; tools: AssistantToolEvent[] };
type WriteRequest = { controller: AbortController; question?: string; draft?: string; tools: AssistantToolEvent[] };

const general: Context = { runId: null, runTitle: null };

function pendingConversation(
  sessionId: string | null,
  context: Context = general,
  meta?: Pick<Conversation, 'parentSessionId' | 'branchUpToMsgId'>,
): Conversation {
  return { ...context, ...meta, sessionId, exchanges: sessionId ? null : [], failed: false };
}

function readConversation(detail: AssistantSessionDetail, context: Context): Conversation {
  const exchanges: Exchange[] = [];
  for (const { id, role, content, citations, tools } of detail.messages) {
    if (role === 'user') {
      exchanges.push({ question: content });
    } else if (role === 'assistant') {
      const reply = { sessionId: detail.sessionId, messageId: id, answer: content, citations: citations ?? [], tools };
      const preceding = exchanges.at(-1);
      if (preceding?.question !== undefined && !preceding.reply) preceding.reply = reply;
      else exchanges.push({ reply });
    }
  }
  return {
    sessionId: detail.sessionId,
    runId: detail.runId === undefined ? context.runId : detail.runId,
    runTitle: detail.runTitle ?? context.runTitle,
    parentSessionId: detail.parentSessionId ?? null,
    branchUpToMsgId: detail.branchUpToMsgId ?? null,
    exchanges,
    failed: false,
  };
}

function summarize(detail: AssistantSessionDetail, conversation: Conversation): AssistantSessionSummary {
  const { sessionId, title, createdAt, updatedAt, messages } = detail;
  return {
    sessionId, title, createdAt, updatedAt,
    runId: conversation.runId, runTitle: conversation.runTitle,
    parentSessionId: detail.parentSessionId ?? conversation.parentSessionId ?? null,
    branchUpToMsgId: detail.branchUpToMsgId ?? conversation.branchUpToMsgId ?? null,
    messageCount: messages.length,
  };
}

function mergeTool(tools: AssistantToolEvent[], tool: AssistantToolEvent) {
  return tools.some(({ callId }) => callId === tool.callId)
    ? tools.map((previous) => previous.callId === tool.callId ? { ...previous, ...tool } : previous)
    : [...tools, tool];
}

function failure(cause: unknown, message: string) {
  return cause instanceof ApiError ? cause.message : message;
}

const initialState = {
  sessions: [] as AssistantSessionSummary[],
  active: pendingConversation(null),
  draft: '',
  error: '',
  live: null as LiveTurn | null,
  stopped: false,
  creating: false,
  branching: false,
  deleting: null as string | null,
  loadingSessions: false,
};

export function useAssistant(onSessionChanged: (sessionId: string | null) => void) {
  const [state, setState] = useState(initialState);
  const selection = useRef<string | null>(null);
  const restoreLatest = useRef(true);
  const preferredContext = useRef<Context>(general);
  const listLoaded = useRef(false);
  const listRequest = useRef<AbortController | null>(null);
  const removed = useRef(new Set<string>());
  const writer = useRef<WriteRequest | null>(null);
  const branching = useRef(false);
  const deletion = useRef<{ sessionId: string; controller: AbortController } | null>(null);
  const notify = useToast();

  const abortWrite = useCallback(() => {
    const pending = writer.current;
    writer.current = null;
    pending?.controller.abort();
    return pending;
  }, []);

  const stop = useCallback(() => {
    const pending = abortWrite();
    if (!pending) return;
    setState((current) => {
      const tools = pending.tools.filter(({ status }) => status !== 'running');
      const active = tools.length && current.active.exchanges
        ? { ...current.active, exchanges: [...current.active.exchanges, { question: pending.question, tools }] }
        : current.active;
      return {
        ...current, active, live: null, creating: false, stopped: !!pending.question,
        draft: current.draft || pending.draft || '',
      };
    });
  }, [abortWrite]);

  const select = useCallback((sessionId: string | null, binding?: AssistantBinding) => {
    restoreLatest.current = false;
    if (sessionId && (sessionId === selection.current || sessionId === deletion.current?.sessionId)) return;
    selection.current = sessionId;
    abortWrite();
    setState((current) => {
      const summary = current.sessions.find((session) => session.sessionId === sessionId);
      const context = binding ?? { runId: summary?.runId ?? null, runTitle: summary?.runTitle ?? null };
      return {
        ...current,
        active: pendingConversation(sessionId, context, {
          parentSessionId: summary?.parentSessionId ?? null,
          branchUpToMsgId: summary?.branchUpToMsgId ?? null,
        }),
        draft: '', error: '', live: null, stopped: false, creating: false,
      };
    });
  }, [abortWrite]);

  const activate = useCallback((binding?: AssistantBinding) => {
    if (restoreLatest.current && binding) {
      preferredContext.current = binding;
      setState((current) => ({ ...current, active: pendingConversation(null, binding) }));
    }
    if (listLoaded.current || listRequest.current) return;
    const controller = new AbortController();
    listRequest.current = controller;
    setState((current) => ({ ...current, loadingSessions: true }));
    void listConversations(controller.signal).then((summaries) => {
      if (controller.signal.aborted) return;
      listLoaded.current = true;
      const available = summaries.filter(({ sessionId }) => !removed.current.has(sessionId));
      setState((current) => {
        const existing = new Set(current.sessions.map(({ sessionId }) => sessionId));
        return {
          ...current,
          sessions: [...current.sessions, ...available.filter(({ sessionId }) => !existing.has(sessionId))],
        };
      });
      if (restoreLatest.current) {
        const runId = preferredContext.current.runId;
        const latest = runId ? available.find((summary) => summary.runId === runId) : available[0];
        restoreLatest.current = false;
        if (latest) select(latest.sessionId);
      }
    }).catch(() => {
      // 读取历史失败时，仍可新建对话或继续当前会话。
    }).finally(() => {
      if (listRequest.current !== controller) return;
      listRequest.current = null;
      setState((current) => ({ ...current, loadingSessions: false }));
    });
  }, [select]);

  const loadingId = state.active.exchanges === null ? state.active.sessionId : null;
  useEffect(() => {
    if (!loadingId) return;
    const controller = new AbortController();
    const { signal } = controller;
    void getConversation(loadingId, signal).then((detail) => {
      if (signal.aborted) return;
      setState((current) => {
        if (current.active.sessionId !== loadingId) return current;
        const active = readConversation(detail, current.active);
        const summary = summarize(detail, active);
        const sessions = current.sessions.some(({ sessionId }) => sessionId === loadingId)
          ? current.sessions.map((session) => session.sessionId === loadingId ? summary : session)
          : [summary, ...current.sessions];
        return { ...current, active, sessions };
      });
    }).catch((cause: unknown) => {
      if (!signal.aborted) {
        setState((current) => current.active.sessionId === loadingId ? {
          ...current,
          active: { ...current.active, exchanges: [], failed: true },
          error: failure(cause, '没有读取到会话，请重试。'),
        } : current);
      }
    });
    return () => controller.abort();
  }, [loadingId]);

  useEffect(() => {
    window.addEventListener('pagehide', stop);
    return () => {
      window.removeEventListener('pagehide', stop);
      abortWrite();
      listRequest.current?.abort();
      listRequest.current = null;
      deletion.current?.controller.abort();
      deletion.current = null;
    };
  }, [abortWrite, stop]);

  function updateDraft(draft: string) {
    setState((current) => ({ ...current, draft }));
  }

  function prepareDraft(binding: AssistantBinding, draft: string) {
    restoreLatest.current = false;
    if (state.active.runId !== binding.runId || state.active.failed) {
      const recent = state.sessions.find(({ runId }) => runId === binding.runId);
      select(recent?.sessionId ?? null, binding);
    }
    activate();
    setState((current) => ({ ...current, draft, error: '' }));
  }

  async function create(context: Context, pending: WriteRequest) {
    const detail = await createConversation(context.runId, pending.controller.signal);
    if (writer.current !== pending) return null;
    const active = readConversation(detail, context);
    selection.current = detail.sessionId;
    setState((current) => ({
      ...current, active,
      sessions: [summarize(detail, active), ...current.sessions.filter(({ sessionId }) => sessionId !== detail.sessionId)],
    }));
    onSessionChanged(detail.sessionId);
    return detail.sessionId;
  }

  async function startNew(binding?: AssistantBinding) {
    if (deletion.current || state.creating || state.branching || branching.current) return;
    restoreLatest.current = false;
    abortWrite();
    const pending = { controller: new AbortController(), tools: [] };
    writer.current = pending;
    setState((current) => ({ ...current, creating: true, draft: '', live: null, stopped: false, error: '' }));
    try {
      await create(binding ?? general, pending);
    } catch (cause) {
      if (writer.current === pending) {
        setState((current) => ({ ...current, error: failure(cause, '没有创建会话，请重试。') }));
      }
    } finally {
      if (writer.current === pending) {
        writer.current = null;
        setState((current) => ({ ...current, creating: false }));
      }
    }
  }

  async function send(message: string) {
    const question = message.trim();
    const { active } = state;
    if (!question || writer.current || deletion.current || state.branching || branching.current
      || active.exchanges === null || active.failed) return;
    const pending: WriteRequest = { controller: new AbortController(), question, draft: message, tools: [] };
    writer.current = pending;
    restoreLatest.current = false;
    setState((current) => ({ ...current, draft: '', error: '', stopped: false, live: { question, answer: '', tools: [] } }));
    try {
      const sessionId = active.sessionId ?? await create(active, pending);
      if (!sessionId || writer.current !== pending) return;
      const reply = await streamAssistantChat(active.runId, question, sessionId, {
        onDelta: (text) => {
          if (writer.current !== pending) return;
          setState((current) => current.live
            ? { ...current, live: { ...current.live, answer: current.live.answer + text } } : current);
        },
        onTool: (tool) => {
          if (writer.current !== pending) return;
          const tools = pending.tools = mergeTool(pending.tools, tool);
          setState((current) => current.live ? { ...current, live: { ...current.live, tools } } : current);
        },
      }, pending.controller.signal);
      if (writer.current !== pending) return;
      const tools = (reply.tools ?? []).reduce(mergeTool, pending.tools);
      const now = new Date().toISOString();
      const title = Array.from(question.replace(/\p{White_Space}+/gu, ' ').trim()).slice(0, 40).join('');
      selection.current = reply.sessionId;
      setState((current) => {
        const existing = current.sessions.find((session) => session.sessionId === reply.sessionId);
        const updated = {
          sessionId: reply.sessionId,
          title: existing?.messageCount ? existing.title : title,
          runId: current.active.runId,
          runTitle: current.active.runTitle,
          parentSessionId: current.active.parentSessionId ?? existing?.parentSessionId ?? null,
          branchUpToMsgId: current.active.branchUpToMsgId ?? existing?.branchUpToMsgId ?? null,
          messageCount: (existing?.messageCount ?? 0) + 2,
          createdAt: existing?.createdAt ?? now,
          updatedAt: now,
        };
        return {
          ...current,
          sessions: [updated, ...current.sessions.filter((session) => session.sessionId !== reply.sessionId)],
          active: {
            ...current.active, sessionId: reply.sessionId,
            exchanges: [...(current.active.exchanges ?? []), {
              question,
              reply: { ...reply, messageId: reply.messageId, tools },
            }],
          },
        };
      });
      if (sessionId !== reply.sessionId) onSessionChanged(reply.sessionId);
    } catch (cause) {
      if (writer.current !== pending) return;
      const tools = pending.tools.filter(({ status }) => status !== 'running');
      setState((current) => ({
        ...current,
        active: tools.length && current.active.exchanges
          ? { ...current.active, exchanges: [...current.active.exchanges, { question, tools }] }
          : current.active,
        error: failure(cause, '没有收到回答，请重试。'),
        draft: current.draft || message,
      }));
    } finally {
      if (writer.current === pending) {
        writer.current = null;
        setState((current) => ({ ...current, live: null }));
      }
    }
  }

  async function branchFromMessage(messageId: number): Promise<AssistantSessionDetail | null> {
    const origin = state.active;
    const sessionId = origin.sessionId;
    if (!sessionId || state.branching || branching.current || state.creating || !!state.deleting || !!writer.current) {
      return null;
    }
    branching.current = true;
    restoreLatest.current = false;
    setState((current) => ({ ...current, branching: true, error: '' }));
    try {
      const detail = await branchConversation(sessionId, messageId, origin.runId);
      if (selection.current !== sessionId) {
        setState((current) => ({ ...current, branching: false }));
        return null;
      }
      const nextActive = readConversation(detail, origin);
      selection.current = detail.sessionId;
      setState((current) => ({
        ...current,
        branching: false,
        active: nextActive,
        sessions: [
          summarize(detail, nextActive),
          ...current.sessions.filter((session) => session.sessionId !== detail.sessionId),
        ],
      }));
      onSessionChanged(detail.sessionId);
      notify('已从该消息创建分支对话。', 'success');
      return detail;
    } catch (cause) {
      const message = failure(cause, '没有创建分支对话，请重试。');
      setState((current) => ({ ...current, branching: false, error: message }));
      notify(message, 'error');
      return null;
    } finally {
      branching.current = false;
    }
  }

  async function remove(sessionId: string) {
    if (writer.current || deletion.current || state.branching || branching.current || state.active.exchanges === null) return;
    const controller = new AbortController();
    const operation = { sessionId, controller };
    deletion.current = operation;
    setState((current) => ({ ...current, deleting: sessionId }));
    try {
      await deleteConversation(sessionId, controller.signal);
      if (deletion.current !== operation) return;
      removed.current.add(sessionId);
      setState((current) => ({ ...current, sessions: current.sessions.filter((session) => session.sessionId !== sessionId) }));
      if (selection.current === sessionId) {
        const next = state.sessions.find((session) => session.sessionId !== sessionId)?.sessionId ?? null;
        select(next);
        onSessionChanged(next);
      }
      notify('已删除对话', 'success');
    } catch (cause) {
      if (deletion.current === operation) notify(failure(cause, '没有删除会话，请重试。'), 'error');
    } finally {
      if (deletion.current === operation) {
        deletion.current = null;
        setState((current) => ({ ...current, deleting: null }));
      }
    }
  }

  return { ...state, activate, select, updateDraft, prepareDraft, startNew, send, stop, remove, branchFromMessage };
}

export type AssistantState = ReturnType<typeof useAssistant>;
