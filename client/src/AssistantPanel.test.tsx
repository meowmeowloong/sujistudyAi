// @vitest-environment jsdom

import '@testing-library/jest-dom/vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import AssistantPanel from './AssistantPanel';
import { ApiError, askAssistantStream, deleteAssistantSession, getAssistantSession, getKnowledge, listAssistantSessions } from './api';
import type { AssistantMessageItem, AssistantReply, AssistantSessionDetail } from './api';
import { copyText } from './lib/clipboard';

const toast = vi.hoisted(() => vi.fn());

vi.mock('./api', async (importOriginal) => ({
  ...await importOriginal<typeof import('./api')>(),
  askAssistantStream: vi.fn(),
  deleteAssistantSession: vi.fn(),
  getAssistantSession: vi.fn(),
  getKnowledge: vi.fn(),
  listAssistantSessions: vi.fn(),
}));
vi.mock('./components/Toast', () => ({ useToast: () => toast }));
vi.mock('./lib/clipboard', () => ({ copyText: vi.fn() }));

const reply: AssistantReply = {
  sessionId: 'session-1',
  answer: '**分层模型**有助于明确协议职责。',
  citations: [{ pointId: 12, evidenceId: 4, pointName: '网络分层', snippet: null }],
};

const createdAt = '2026-12-02T10:00:00';
const recent = { sessionId: 'recent', title: '近期复习', messageCount: 2, createdAt, updatedAt: createdAt };
const earlier = { sessionId: 'earlier', title: '之前的复习', messageCount: 2, createdAt, updatedAt: createdAt };

function historicalMessages(question: string, answer: string): AssistantMessageItem[] {
  return [
    { id: 1, role: 'user', content: question, citations: [], createdAt },
    { id: 2, role: 'assistant', content: answer, citations: reply.citations, createdAt },
  ];
}

const recentDetail: AssistantSessionDetail = { ...recent, messages: historicalMessages('近期的问题', '近期的回答') };
const earlierDetail: AssistantSessionDetail = { ...earlier, messages: historicalMessages('之前的问题', '之前的回答') };

function deferStream() {
  let onDelta: ((text: string) => void) | undefined;
  let signal: AbortSignal | undefined;
  let resolve!: (value: AssistantReply) => void;
  let reject!: (cause: unknown) => void;
  vi.mocked(askAssistantStream).mockImplementationOnce((_runId, _message, _sessionId, handlers, requestSignal) => {
    onDelta = handlers?.onDelta;
    signal = requestSignal;
    return new Promise((finish, fail) => { resolve = finish; reject = fail; });
  });
  return {
    emit: (text: string) => onDelta?.(text),
    finish: (value: AssistantReply) => resolve(value),
    fail: (cause: unknown) => reject(cause),
    get signal() { return signal; },
  };
}

function openDialog(this: HTMLDialogElement) {
  this.setAttribute('open', '');
}

const showModal = vi.fn(openDialog);

beforeEach(() => {
  vi.clearAllMocks();
  vi.stubGlobal('matchMedia', vi.fn(() => ({ matches: false, addEventListener: vi.fn(), removeEventListener: vi.fn() })));
  Object.defineProperties(HTMLDialogElement.prototype, {
    show: { configurable: true, value: openDialog },
    showModal: { configurable: true, value: showModal },
    close: { configurable: true, value(this: HTMLDialogElement) { this.removeAttribute('open'); } },
  });
  vi.mocked(getKnowledge).mockResolvedValue({ windowDays: 7, totalAnswers: 0, correctAnswers: 0, accuracy: 0, weakPoints: [] });
  vi.mocked(askAssistantStream).mockResolvedValue(reply);
  vi.mocked(listAssistantSessions).mockResolvedValue([]);
  vi.mocked(getAssistantSession).mockImplementation(async (_runId, sessionId) => {
    return sessionId === recent.sessionId ? recentDetail : earlierDetail;
  });
  vi.mocked(deleteAssistantSession).mockResolvedValue(undefined);
  vi.mocked(copyText).mockResolvedValue(undefined);
});

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

describe('AI 助手', () => {
  it('打开考点草稿，兼容中文输入和换行，并能复制回答与跳转引用', async () => {
    const onCitation = vi.fn();
    render(<AssistantPanel runId="run-1" available draftRequest={{ text: '什么是网络分层？' }} onCitation={onCitation} />);

    const input = screen.getByRole('textbox', { name: '问题' });
    expect(input).toHaveValue('什么是网络分层？');
    expect(input).toHaveFocus();
    expect(fireEvent.keyDown(input, { key: 'Enter', isComposing: true })).toBe(true);
    expect(fireEvent.keyDown(input, { key: 'Enter', keyCode: 229 })).toBe(true);
    expect(fireEvent.keyDown(input, { key: 'Enter', shiftKey: true })).toBe(true);
    expect(askAssistantStream).toHaveBeenCalledTimes(0);

    fireEvent.change(input, { target: { value: '什么是网络分层？\n举一个例子。' } });
    fireEvent.keyDown(input, { key: 'Enter' });
    expect(askAssistantStream).toHaveBeenCalledWith(
      'run-1', '什么是网络分层？\n举一个例子。', undefined, { onDelta: expect.any(Function) }, expect.any(AbortSignal),
    );
    const answer = await screen.findByText('分层模型');
    expect(answer.tagName).toBe('STRONG');
    expect(await screen.findByText('近 7 天学习进度')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: '复制回答' }));
    expect(copyText).toHaveBeenCalledWith(reply.answer);
    await waitFor(() => expect(toast).toHaveBeenCalledWith('已复制回答', 'success'));
    expect(screen.getByRole('button', { name: '已复制回答' })).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '网络分层' }));
    expect(onCitation).toHaveBeenCalledWith(12);
    expect(screen.queryByRole('dialog')).toBeNull();
  });

  it('支持快捷提问，离开笔记时取消请求，返回后保留已有对话', async () => {
    const onCitation = vi.fn();
    const { rerender } = render(<AssistantPanel runId="run-1" available draftRequest={null} onCitation={onCitation} />);
    fireEvent.click(screen.getByRole('button', { name: 'AI 助手' }));
    const prompts = within(screen.getByRole('group', { name: '快捷提问' })).getAllByRole('button');
    expect(prompts).toHaveLength(3);
    fireEvent.click(prompts[0]);
    expect(askAssistantStream).toHaveBeenCalledWith(
      'run-1', prompts[0].textContent, undefined, { onDelta: expect.any(Function) }, expect.any(AbortSignal),
    );
    await screen.findByText('分层模型');

    let finish: (value: AssistantReply) => void = () => {};
    vi.mocked(askAssistantStream).mockImplementationOnce(() => new Promise((resolve) => { finish = resolve; }));
    const input = screen.getByRole('textbox', { name: '问题' });
    fireEvent.change(input, { target: { value: '追问' } });
    fireEvent.keyDown(input, { key: 'Enter' });
    const [, , session, , signal] = vi.mocked(askAssistantStream).mock.lastCall!;
    expect(session).toBe('session-1');

    rerender(<AssistantPanel runId="run-1" available={false} draftRequest={null} onCitation={onCitation} />);
    expect(signal?.aborted).toBe(true);
    expect(screen.queryByRole('button', { name: 'AI 助手' })).toBeNull();
    expect(screen.queryByRole('dialog')).toBeNull();
    await act(async () => finish({ ...reply, answer: '过期的回答' }));

    rerender(<AssistantPanel runId="run-1" available draftRequest={null} onCitation={onCitation} />);
    fireEvent.click(screen.getByRole('button', { name: 'AI 助手' }));
    expect(screen.getByText('分层模型')).toBeVisible();
    expect(screen.queryByText('过期的回答')).toBeNull();
    expect(screen.getByRole('textbox', { name: '问题' })).toHaveValue('追问');
  });

  it('移动端使用模态对话框，Escape 恢复入口焦点', async () => {
    vi.mocked(matchMedia).mockReturnValue({ matches: true, addEventListener: vi.fn(), removeEventListener: vi.fn() } as unknown as MediaQueryList);
    render(<AssistantPanel runId="run-1" available draftRequest={null} onCitation={vi.fn()} />);
    const trigger = screen.getByRole('button', { name: 'AI 助手' });
    fireEvent.click(trigger);
    expect(showModal).toHaveBeenCalledTimes(1);
    await screen.findByText('近 7 天学习进度');
    fireEvent.keyDown(screen.getByRole('dialog'), { key: 'Escape' });
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(trigger).toHaveFocus();
  });

  it('打开侧边栏恢复最近会话，保留独立消息与可点击引用', async () => {
    vi.mocked(listAssistantSessions).mockResolvedValue([recent, earlier]);
    vi.mocked(getAssistantSession).mockResolvedValueOnce({ ...recentDetail, messages: [
      { id: 0, role: 'assistant', content: '单独的回答', citations: [], createdAt },
      ...recentDetail.messages,
      { id: 3, role: 'user', content: '单独的问题', citations: [], createdAt },
    ] });
    const onCitation = vi.fn();
    render(<AssistantPanel runId="run-1" available draftRequest={null} onCitation={onCitation} />);
    expect(listAssistantSessions).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: 'AI 助手' }));

    expect(await screen.findByText('近期的回答')).toBeVisible();
    expect(listAssistantSessions).toHaveBeenCalledWith('run-1', expect.any(AbortSignal));
    expect(getAssistantSession).toHaveBeenCalledWith('run-1', recent.sessionId, expect.any(AbortSignal));
    expect(screen.getByRole('combobox', { name: '历史会话' })).toHaveValue(recent.sessionId);
    expect(screen.getByRole('option', { name: '近期复习（4 条消息）' })).toBeVisible();
    expect(screen.getByText('近期的问题')).toBeVisible();
    expect(screen.getByText('单独的回答')).toBeVisible();
    expect(screen.getByText('单独的问题')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '网络分层' }));
    expect(onCitation).toHaveBeenCalledWith(12);
  });

  it('切换会话时中止旧详情，关闭后可重新加载未完成的详情', async () => {
    vi.mocked(listAssistantSessions).mockResolvedValue([recent, earlier]);
    let finishRecent!: (detail: AssistantSessionDetail) => void;
    vi.mocked(getAssistantSession).mockImplementationOnce(() => new Promise((resolve) => { finishRecent = resolve; }));
    render(<AssistantPanel runId="run-1" available draftRequest={null} onCitation={vi.fn()} />);
    fireEvent.click(screen.getByRole('button', { name: 'AI 助手' }));
    const choices = await screen.findByRole('combobox', { name: '历史会话' });
    const recentSignal = vi.mocked(getAssistantSession).mock.calls[0][2];
    fireEvent.change(choices, { target: { value: earlier.sessionId } });
    expect(recentSignal?.aborted).toBe(true);
    expect(await screen.findByText('之前的回答')).toBeVisible();
    await act(async () => finishRecent(recentDetail));
    expect(screen.queryByText('近期的回答')).toBeNull();

    let finishAfterClose!: (detail: AssistantSessionDetail) => void;
    vi.mocked(getAssistantSession).mockImplementationOnce(() => new Promise((resolve) => { finishAfterClose = resolve; }));
    fireEvent.change(choices, { target: { value: recent.sessionId } });
    const closedSignal = vi.mocked(getAssistantSession).mock.lastCall![2];
    fireEvent.click(screen.getByRole('button', { name: '关闭 AI 助手' }));
    expect(closedSignal?.aborted).toBe(true);
    fireEvent.click(screen.getByRole('button', { name: 'AI 助手' }));
    expect(await screen.findByText('近期的回答')).toBeVisible();
    await act(async () => finishAfterClose({ ...recentDetail, messages: historicalMessages('旧问题', '旧回答') }));
    expect(screen.queryByText('旧回答')).toBeNull();

    vi.mocked(getAssistantSession).mockImplementationOnce(() => new Promise(() => {}));
    fireEvent.change(choices, { target: { value: earlier.sessionId } });
    const pageHideSignal = vi.mocked(getAssistantSession).mock.lastCall![2];
    fireEvent(window, new PageTransitionEvent('pagehide', { persisted: true }));
    expect(pageHideSignal?.aborted).toBe(true);
    fireEvent(window, new PageTransitionEvent('pageshow', { persisted: true }));
    expect(await screen.findByText('之前的回答')).toBeVisible();
  });

  it('新对话清空当前问答并保留历史，晚到的列表保留本地新会话', async () => {
    let finishList!: (sessions: typeof recent[]) => void;
    vi.mocked(listAssistantSessions).mockImplementationOnce(() => new Promise((resolve) => { finishList = resolve; }));
    render(<AssistantPanel runId="run-1" available draftRequest={null} onCitation={vi.fn()} />);
    fireEvent.click(screen.getByRole('button', { name: 'AI 助手' }));
    const input = screen.getByRole('textbox', { name: '问题' });
    fireEvent.change(input, { target: { value: '新问题\n\n请举例' } });
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    expect(await screen.findByText('分层模型')).toBeVisible();
    await act(async () => finishList([recent, earlier]));
    const choices = screen.getByRole('combobox', { name: '历史会话' });
    expect(choices).toHaveValue(reply.sessionId);
    expect(within(choices).getAllByRole('option')[1]).toHaveTextContent('新问题 请举例（2 条消息）');
    expect(getAssistantSession).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole('button', { name: '新对话' }));
    expect(choices).toHaveValue('');
    expect(screen.queryByText('分层模型')).toBeNull();
    expect(screen.getByRole('group', { name: '快捷提问' })).toBeVisible();
    expect(within(choices).getByRole('option', { name: '新问题 请举例（2 条消息）' })).toBeInTheDocument();
    expect(within(choices).getByRole('option', { name: '近期复习（2 条消息）' })).toBeInTheDocument();
    expect(deleteAssistantSession).not.toHaveBeenCalled();
  });

  it('二次确认删除会话，切换下一条会话并在历史空时回到快捷提问', async () => {
    vi.mocked(listAssistantSessions).mockResolvedValue([recent, earlier]);
    render(<AssistantPanel runId="run-1" available draftRequest={null} onCitation={vi.fn()} />);
    fireEvent.click(screen.getByRole('button', { name: 'AI 助手' }));
    await screen.findByText('近期的回答');
    fireEvent.click(screen.getByRole('button', { name: '删除会话' }));
    expect(deleteAssistantSession).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: '取消' }));
    expect(screen.queryByRole('button', { name: '确认删除' })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: '删除会话' }));
    fireEvent.click(screen.getByRole('button', { name: '确认删除' }));

    expect(await screen.findByText('之前的回答')).toBeVisible();
    expect(deleteAssistantSession).toHaveBeenNthCalledWith(1, 'run-1', recent.sessionId);
    expect(screen.getByRole('combobox', { name: '历史会话' })).toHaveValue(earlier.sessionId);
    expect(screen.queryByRole('option', { name: '近期复习（2 条消息）' })).toBeNull();
    expect(toast).toHaveBeenCalledWith('已删除对话', 'success');

    let finishDelete!: () => void;
    vi.mocked(deleteAssistantSession).mockImplementationOnce(() => new Promise((resolve) => { finishDelete = resolve; }));
    fireEvent.click(screen.getByRole('button', { name: '删除会话' }));
    fireEvent.click(screen.getByRole('button', { name: '确认删除' }));
    fireEvent.click(screen.getByRole('button', { name: '新对话' }));
    fireEvent.click(screen.getByRole('button', { name: '哪些概念最容易混淆？' }));
    expect(await screen.findByText('分层模型')).toBeVisible();
    await act(async () => finishDelete());
    expect(deleteAssistantSession).toHaveBeenNthCalledWith(2, 'run-1', earlier.sessionId);
    expect(screen.getByRole('combobox', { name: '历史会话' })).toHaveValue(reply.sessionId);
    expect(screen.queryByRole('option', { name: '之前的复习（2 条消息）' })).toBeNull();
    expect(screen.getByText('分层模型')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: '删除会话' }));
    fireEvent.click(screen.getByRole('button', { name: '确认删除' }));
    expect(await screen.findByRole('group', { name: '快捷提问' })).toBeVisible();
    expect(deleteAssistantSession).toHaveBeenNthCalledWith(3, 'run-1', reply.sessionId);
    expect(screen.queryByRole('combobox', { name: '历史会话' })).toBeNull();
  });

  it('历史列表加载失败时静默降级，仍可正常发送问题', async () => {
    vi.mocked(listAssistantSessions).mockRejectedValueOnce(new Error('加载历史失败'));
    render(<AssistantPanel runId="run-1" available draftRequest={null} onCitation={vi.fn()} />);
    fireEvent.click(screen.getByRole('button', { name: 'AI 助手' }));
    await screen.findByText('近 7 天学习进度');
    expect(listAssistantSessions).toHaveBeenCalledTimes(1);
    expect(screen.queryByRole('alert')).toBeNull();
    expect(screen.queryByRole('combobox', { name: '历史会话' })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: '哪些概念最容易混淆？' }));
    expect(await screen.findByText('分层模型')).toBeVisible();
    expect(askAssistantStream).toHaveBeenCalledWith(
      'run-1', '哪些概念最容易混淆？', undefined, { onDelta: expect.any(Function) }, expect.any(AbortSignal),
    );
    expect(toast).not.toHaveBeenCalled();
  });

  it('边接收边渲染 Markdown 和公式，仅在接近底部时跟随，完成后显示正式答复和引用', async () => {
    const stream = deferStream();
    render(<AssistantPanel runId="run-1" available draftRequest={{ text: '解释分层模型。' }} onCitation={vi.fn()} />);
    const log = screen.getByRole('log');
    let scrollTop = 0;
    Object.defineProperties(log, {
      scrollHeight: { get: () => 400 + (log.querySelector('.assistant-answer')?.textContent?.length ?? 0) * 20 },
      clientHeight: { value: 100 },
      scrollTop: {
        get: () => scrollTop,
        set: (value: number) => { scrollTop = Math.min(value, log.scrollHeight - log.clientHeight); },
      },
    });
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    expect(screen.getByText('解释分层模型。')).toBeVisible();
    expect(log.querySelector('.assistant-answer.assistant-streaming')).toBeVisible();
    expect(scrollTop).toBe(300);

    log.scrollTop = 252;
    fireEvent.scroll(log);
    act(() => stream.emit('**分层'));
    expect(screen.getByText('**分层')).toBeVisible();
    expect(scrollTop).toBe(log.scrollHeight - log.clientHeight);

    log.scrollTop = 100;
    fireEvent.scroll(log);
    act(() => stream.emit('模型**\n\n$x^2$'));
    expect(screen.getByText('分层模型').tagName).toBe('STRONG');
    expect(log.querySelector('.assistant-streaming .katex')).toBeVisible();
    expect(scrollTop).toBe(100);
    expect(screen.queryByRole('button', { name: '网络分层' })).toBeNull();
    expect(screen.queryByRole('combobox', { name: '历史会话' })).toBeNull();

    await act(async () => stream.finish(reply));
    expect(log.querySelector('.assistant-streaming')).toBeNull();
    expect(log.querySelector('.katex')).toBeNull();
    expect(screen.getByRole('button', { name: '网络分层' })).toBeVisible();
    expect(screen.getByRole('option', { name: '解释分层模型。（2 条消息）' })).toBeVisible();
    expect(scrollTop).toBe(100);
  });

  it('停止生成中止流并恢复原草稿，晚到的回调不会污染下一次提问', async () => {
    const stopped = deferStream();
    render(<AssistantPanel runId="run-1" available draftRequest={{ text: '  请详细说明。' }} onCitation={vi.fn()} />);
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    act(() => stopped.emit('尚未完成'));
    expect(screen.getByText('尚未完成')).toBeVisible();
    const stop = screen.getByRole('button', { name: '停止生成' });
    expect(stop).toBeEnabled();
    expect(stop).toHaveAttribute('type', 'button');
    fireEvent.click(stop);

    expect(stopped.signal?.aborted).toBe(true);
    expect(screen.getByText('已停止生成')).toBeVisible();
    expect(screen.getByRole('textbox', { name: '问题' })).toHaveValue('  请详细说明。');
    expect(screen.queryByText('尚未完成')).toBeNull();
    expect(screen.queryByRole('combobox', { name: '历史会话' })).toBeNull();

    const retry = deferStream();
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    expect(screen.queryByText('已停止生成')).toBeNull();
    await act(async () => {
      stopped.emit('过期增量');
      stopped.finish({ ...reply, answer: '过期回答' });
      retry.emit('新的增量');
    });
    expect(screen.queryByText('过期增量')).toBeNull();
    expect(screen.queryByText('过期回答')).toBeNull();
    expect(screen.getByText('新的增量')).toBeVisible();
    expect(screen.getByRole('button', { name: '停止生成' })).toBeEnabled();
    await act(async () => retry.finish(reply));
    expect(screen.getByRole('option', { name: '请详细说明。（2 条消息）' })).toBeVisible();
  });

  it('流式错误后丢弃增量、保留新草稿并允许再次提问', async () => {
    const stream = deferStream();
    const props = { runId: 'run-1', available: true, onCitation: vi.fn() };
    const { rerender } = render(<AssistantPanel {...props} draftRequest={{ text: '原问题' }} />);
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    act(() => stream.emit('未校验的答复'));
    rerender(<AssistantPanel {...props} draftRequest={{ text: '新草稿' }} />);
    await act(async () => stream.fail(new ApiError('回答引用校验失败。', 500)));
    expect(screen.getByRole('alert')).toHaveTextContent('回答引用校验失败。');
    expect(screen.queryByText('未校验的答复')).toBeNull();
    expect(screen.queryByRole('combobox', { name: '历史会话' })).toBeNull();
    expect(screen.getByRole('textbox', { name: '问题' })).toHaveValue('新草稿');
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    expect(await screen.findByText('分层模型')).toBeVisible();
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('关闭抽屉中止当前流，重新打开时恢复草稿和原有历史', async () => {
    vi.mocked(listAssistantSessions).mockResolvedValue([recent]);
    const stream = deferStream();
    render(<AssistantPanel runId="run-1" available draftRequest={{ text: '追问近期内容' }} onCitation={vi.fn()} />);
    await screen.findByText('近期的回答');
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    act(() => stream.emit('即将关闭'));
    fireEvent.click(screen.getByRole('button', { name: '关闭 AI 助手' }));
    expect(stream.signal?.aborted).toBe(true);
    expect(screen.queryByRole('dialog')).toBeNull();
    await act(async () => stream.fail(new ApiError('晚到的错误', 500)));

    fireEvent.click(screen.getByRole('button', { name: 'AI 助手' }));
    expect(screen.getByText('近期的回答')).toBeVisible();
    expect(screen.getByRole('textbox', { name: '问题' })).toHaveValue('追问近期内容');
    expect(screen.queryByText('即将关闭')).toBeNull();
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('切换历史会话和新建对话均中止当前流', async () => {
    vi.mocked(listAssistantSessions).mockResolvedValue([recent, earlier]);
    const first = deferStream();
    render(<AssistantPanel runId="run-1" available draftRequest={{ text: '追问近期内容' }} onCitation={vi.fn()} />);
    await screen.findByText('近期的回答');
    const textbox = screen.getByRole('textbox', { name: '问题' });
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    act(() => first.emit('当前对话的增量'));

    const choices = screen.getByRole('combobox', { name: '历史会话' });
    fireEvent.change(choices, { target: { value: earlier.sessionId } });
    expect(first.signal?.aborted).toBe(true);
    expect(await screen.findByText('之前的回答')).toBeVisible();
    await act(async () => first.finish({ ...reply, answer: '跨会话的回答' }));
    expect(screen.queryByText('跨会话的回答')).toBeNull();
    expect(screen.queryByText('当前对话的增量')).toBeNull();
    expect(choices).toHaveValue(earlier.sessionId);

    const second = deferStream();
    fireEvent.change(textbox, { target: { value: '追问之前的内容' } });
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    fireEvent.click(screen.getByRole('button', { name: '新对话' }));
    expect(second.signal?.aborted).toBe(true);
    await act(async () => second.finish(reply));
    expect(choices).toHaveValue('');
    expect(screen.getByRole('textbox', { name: '问题' })).toHaveValue('');
    expect(screen.getByRole('group', { name: '快捷提问' })).toBeVisible();
    expect(screen.queryByText('分层模型')).toBeNull();
  });

  it.each(['页面离开', '切换笔记', '卸载'])('%s时取消生成', async (action) => {
    const stream = deferStream();
    const props = { available: true, draftRequest: { text: '待回答的问题' }, onCitation: vi.fn() };
    const { rerender, unmount } = render(<AssistantPanel runId="run-1" {...props} />);
    fireEvent.click(screen.getByRole('button', { name: '发送' }));
    act(() => stream.emit('旧增量'));
    if (action === '页面离开') fireEvent(window, new PageTransitionEvent('pagehide'));
    else if (action === '切换笔记') rerender(<AssistantPanel runId="run-2" {...props} />);
    else unmount();

    expect(stream.signal?.aborted).toBe(true);
    await act(async () => stream.finish({ ...reply, answer: '旧回答' }));
    expect(screen.queryByText('旧增量')).toBeNull();
    expect(screen.queryByText('旧回答')).toBeNull();
  });
});
