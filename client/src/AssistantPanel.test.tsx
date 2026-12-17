// @vitest-environment jsdom

import '@testing-library/jest-dom/vitest';
import { cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import AssistantPanel from './AssistantPanel';
import { getKnowledge } from './api';
import type { AssistantToolEvent } from './api';
import { copyText } from './lib/clipboard';
import type { AssistantState } from './lib/useAssistant';

const toast = vi.hoisted(() => vi.fn());

vi.mock('./api', async (importOriginal) => ({
  ...await importOriginal<typeof import('./api')>(),
  getKnowledge: vi.fn(),
}));
vi.mock('./components/Toast', () => ({ useToast: () => toast }));
vi.mock('./lib/clipboard', () => ({ copyText: vi.fn() }));

const createdAt = '2026-12-02T10:00:00';
const recent = { sessionId: 'recent', runId: 'run-1', title: '近期复习', messageCount: 2, createdAt, updatedAt: createdAt };
const earlier = { sessionId: 'earlier', runId: null, title: '之前的复习', messageCount: 2, createdAt, updatedAt: createdAt };

function makeState(overrides: Partial<AssistantState> = {}): AssistantState {
  return {
    sessions: [recent, earlier],
    active: {
      sessionId: 'recent',
      runId: 'run-1',
      runTitle: '计算机网络',
      exchanges: [],
      failed: false,
    },
    live: null,
    stopped: false,
    draft: '',
    error: '',
    loadingSessions: false,
    creating: false,
    deleting: null,
    activate: vi.fn(),
    select: vi.fn(),
    startNew: vi.fn(),
    remove: vi.fn(),
    send: vi.fn(),
    stop: vi.fn(),
    setDraft: vi.fn(),
    ...overrides,
  } as unknown as AssistantState;
}

beforeEach(() => {
  vi.clearAllMocks();
  vi.mocked(getKnowledge).mockResolvedValue({ windowDays: 7, totalAnswers: 0, correctAnswers: 0, accuracy: 0, weakPoints: [] });
  vi.mocked(copyText).mockResolvedValue(undefined);
});

afterEach(() => {
  cleanup();
});

describe('AI 助手', () => {
  it('兼容中文输入与换行，并支持发送提问与学习进度展示', async () => {
    const assistant = makeState({ draft: '什么是网络分层？' });
    render(
      <AssistantPanel
        assistant={assistant}
        headingId="assistant-heading"
        contextTitle="计算机网络"
        note={{ runId: 'run-1', runTitle: '计算机网络' }}
        headerActions={<button type="button">关闭</button>}
        onSelect={assistant.select}
        onNavigate={vi.fn()}
      />,
    );

    const input = screen.getByRole('textbox', { name: '问题' });
    expect(input).toHaveValue('什么是网络分层？');
    expect(fireEvent.keyDown(input, { key: 'Enter', isComposing: true })).toBe(true);
    expect(fireEvent.keyDown(input, { key: 'Enter', keyCode: 229 })).toBe(true);
    expect(fireEvent.keyDown(input, { key: 'Enter', shiftKey: true })).toBe(true);
    expect(assistant.send).not.toHaveBeenCalled();

    fireEvent.keyDown(input, { key: 'Enter' });
    expect(assistant.send).toHaveBeenCalledWith('什么是网络分层？');
    expect(await screen.findByText('近 7 天学习进度')).toBeVisible();
  });

  it('通用助手模式展示通用快捷提问', () => {
    const assistant = makeState({
      active: {
        sessionId: 'general-1',
        runId: null,
        runTitle: null,
        exchanges: [],
        failed: false,
      },
    });
    render(
      <AssistantPanel
        assistant={assistant}
        headingId="assistant-heading"
        contextTitle={null}
        headerActions={<button type="button">关闭</button>}
        onSelect={assistant.select}
        onNavigate={vi.fn()}
      />,
    );

    expect(screen.getByText('通用助手')).toBeVisible();
    const prompts = within(screen.getByRole('group', { name: '快捷提问' })).getAllByRole('button');
    expect(prompts).toHaveLength(2);
    fireEvent.click(prompts[0]);
    expect(assistant.send).toHaveBeenCalledWith(prompts[0].textContent ?? '');
  });

  it('展示工具调用卡片并支持点击跳转模拟卷', () => {
    const tools: AssistantToolEvent[] = [
      {
        callId: 'call-1',
        name: 'generate_mock_paper',
        status: 'completed',
        summary: '已生成计算机网络模拟卷',
        paperId: 42,
        runId: 'run-1',
      },
    ];
    const assistant = makeState({
      active: {
        sessionId: 'general-1',
        runId: null,
        runTitle: null,
        exchanges: [{
          question: '帮我出一套模拟卷',
          reply: {
            sessionId: 'general-1',
            answer: '已为你生成模拟卷。',
            citations: [],
            tools,
          },
        }],
        failed: false,
      },
    });
    const onNavigate = vi.fn();
    render(
      <AssistantPanel
        assistant={assistant}
        headingId="assistant-heading"
        contextTitle={null}
        headerActions={<button type="button">关闭</button>}
        onSelect={assistant.select}
        onNavigate={onNavigate}
      />,
    );

    expect(screen.getByText('生成模拟卷')).toBeVisible();
    expect(screen.getByText('已完成')).toBeVisible();
    fireEvent.click(screen.getByRole('link', { name: /查看模拟卷/ }));
    expect(onNavigate).toHaveBeenCalledWith('/?runId=run-1&paperId=42');
  });

  it('支持切换历史会话、新建对话与二次确认删除会话', () => {
    const assistant = makeState();
    render(
      <AssistantPanel
        assistant={assistant}
        headingId="assistant-heading"
        contextTitle="计算机网络"
        note={{ runId: 'run-1', runTitle: '计算机网络' }}
        headerActions={<button type="button">关闭</button>}
        onSelect={assistant.select}
        onNavigate={vi.fn()}
      />,
    );

    fireEvent.click(screen.getByRole('button', { name: '历史会话' }));
    fireEvent.click(screen.getByRole('option', { name: /之前的复习/ }));
    expect(assistant.select).toHaveBeenCalledWith('earlier');

    fireEvent.click(screen.getByRole('button', { name: '新对话' }));
    expect(assistant.startNew).toHaveBeenCalled();

    fireEvent.click(screen.getByRole('button', { name: '删除会话' }));
    expect(screen.getByRole('button', { name: '确认删除' })).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '确认删除' }));
    expect(assistant.remove).toHaveBeenCalledWith('recent');
  });

  it('流式生成中展示停止按钮并可触发中止', () => {
    const assistant = makeState({
      live: {
        question: '什么是 TCP？',
        answer: '半截回答',
        tools: [],
      },
    });
    render(
      <AssistantPanel
        assistant={assistant}
        headingId="assistant-heading"
        contextTitle="计算机网络"
        note={{ runId: 'run-1', runTitle: '计算机网络' }}
        headerActions={<button type="button">关闭</button>}
        onSelect={assistant.select}
        onNavigate={vi.fn()}
      />,
    );

    expect(screen.getByText('半截回答')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '停止生成' }));
    expect(assistant.stop).toHaveBeenCalled();
  });
});
