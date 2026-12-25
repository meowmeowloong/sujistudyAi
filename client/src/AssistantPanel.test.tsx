// @vitest-environment jsdom

import '@testing-library/jest-dom/vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { useEffect } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import AssistantPanel from './AssistantPanel';
import { ApiError, branchConversation, getConversation, getKnowledge, listConversations } from './api';
import type { AssistantSessionDetail, AssistantSessionSummary, AssistantToolEvent } from './api';
import { copyText } from './lib/clipboard';
import { useAssistant } from './lib/useAssistant';
import type { AssistantState } from './lib/useAssistant';

const toast = vi.hoisted(() => vi.fn());

vi.mock('./api', async (importOriginal) => ({
  ...await importOriginal<typeof import('./api')>(),
  branchConversation: vi.fn(),
  getConversation: vi.fn(),
  getKnowledge: vi.fn(),
  listConversations: vi.fn(),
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
    branching: false,
    deleting: null,
    activate: vi.fn(),
    select: vi.fn(),
    startNew: vi.fn(),
    remove: vi.fn(),
    send: vi.fn(),
    stop: vi.fn(),
    branchFromMessage: vi.fn(),
    setDraft: vi.fn(),
    ...overrides,
  } as unknown as AssistantState;
}

beforeEach(() => {
  vi.clearAllMocks();
  vi.mocked(listConversations).mockReset();
  vi.mocked(listConversations).mockResolvedValue([]);
  vi.mocked(getConversation).mockReset();
  vi.mocked(branchConversation).mockReset();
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

  it('展示目录整理与补充待确定考点工具卡片并跳转复习笔记', () => {
    const tools: AssistantToolEvent[] = [
      {
        callId: 'call-reorg',
        name: 'reorganize_note_outline',
        status: 'completed',
        summary: '已重新整理复习笔记目录，共归并排序 12 个考点。',
        runId: 'run-1',
      },
      {
        callId: 'call-sup',
        name: 'supplement_uncertain_points',
        status: 'completed',
        summary: '已为 3 个待确定考点新增 AI 补充卡片（保留原「待确定」标签）。',
        runId: 'run-1',
      },
    ];
    const assistant = makeState({
      active: {
        sessionId: 'note-1',
        runId: 'run-1',
        runTitle: '计网',
        exchanges: [{
          question: '整理目录并补充待确定考点',
          reply: { sessionId: 'note-1', answer: '已完成整理与补充。', citations: [], tools },
        }],
        failed: false,
      },
    });
    const onNavigate = vi.fn();
    render(
      <AssistantPanel
        assistant={assistant}
        headingId="assistant-heading"
        contextTitle="计网"
        headerActions={<button type="button">关闭</button>}
        onSelect={assistant.select}
        onNavigate={onNavigate}
      />,
    );

    expect(screen.getByText('整理笔记目录')).toBeVisible();
    expect(screen.getByText('补充待确定考点')).toBeVisible();
    const links = screen.getAllByRole('link', { name: /查看复习笔记/ });
    expect(links).toHaveLength(2);
    fireEvent.click(links[0]);
    expect(onNavigate).toHaveBeenCalledWith('/?runId=run-1');
  });

  it('已完成工具调用默认折叠详情，点击摘要后再展开', () => {
    const tools: AssistantToolEvent[] = [
      {
        callId: 'call-search',
        name: 'search_material_evidence',
        status: 'completed',
        summary: '匹配到 15 个复习笔记考点：停止等待协议性能评估',
        runId: 'run-1',
      },
    ];
    const assistant = makeState({
      active: {
        sessionId: 'note-1',
        runId: 'run-1',
        runTitle: '计网',
        exchanges: [{
          question: '继续下一个',
          reply: { sessionId: 'note-1', answer: '好的，我们继续讲解滑动窗口。', citations: [], tools },
        }],
        failed: false,
      },
    });
    render(
      <AssistantPanel
        assistant={assistant}
        headingId="assistant-heading"
        contextTitle="计网"
        headerActions={<button type="button">关闭</button>}
        onSelect={assistant.select}
        onNavigate={vi.fn()}
      />,
    );

    expect(screen.getByText('检索材料证据')).toBeVisible();
    const details = document.querySelector('details.assistant-tool-details');
    expect(details).not.toBeNull();
    expect(details).not.toHaveAttribute('open');
    fireEvent.click(screen.getByText('检索材料证据'));
    expect(details).toHaveAttribute('open');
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

describe('AI 助手分支对话', () => {
  const parentSummary: AssistantSessionSummary = {
    sessionId: 'parent', title: '父对话', runId: 'run-1', runTitle: '计算机网络',
    messageCount: 4, createdAt, updatedAt: createdAt,
  };
  const parentDetail: AssistantSessionDetail = {
    sessionId: 'parent',
    title: '父对话',
    runId: 'run-1',
    runTitle: '计算机网络',
    createdAt,
    updatedAt: createdAt,
    messages: [
      { id: 11, role: 'user', content: '父问题一', citations: [], createdAt },
      { id: 12, role: 'assistant', content: '父回答一', citations: [], createdAt },
      { id: 13, role: 'user', content: '父问题二', citations: [], createdAt },
      { id: 14, role: 'assistant', content: '父回答二', citations: [], createdAt },
    ],
  };
  const childDetail: AssistantSessionDetail = {
    sessionId: 'child',
    title: '父对话',
    runId: 'run-1',
    runTitle: '计算机网络',
    parentSessionId: 'parent',
    branchUpToMsgId: 12,
    createdAt,
    updatedAt: createdAt,
    messages: [
      { id: 11, role: 'user', content: '父问题一', citations: [], createdAt },
      { id: 12, role: 'assistant', content: '父回答一', citations: [], createdAt },
    ],
  };

  function BranchHarness({ onSessionChanged }: { onSessionChanged: (sessionId: string | null) => void }) {
    const assistant = useAssistant(onSessionChanged);
    const { select, activate } = assistant;
    useEffect(() => {
      select('parent');
      activate();
    }, [activate, select]);
    return <AssistantPanel
      assistant={assistant}
      headingId="assistant-heading"
      contextTitle="计算机网络"
      headerActions={<button type="button">关闭</button>}
      onSelect={assistant.select}
      onNavigate={vi.fn()}
    />;
  }

  it('只为带消息编号的回答展示分支按钮，缺少编号的旧消息正常显示', () => {
    const assistant = makeState({
      active: {
        sessionId: 'recent',
        runId: 'run-1',
        runTitle: '计算机网络',
        exchanges: [
          {
            question: '带编号的问题',
            reply: { sessionId: 'recent', messageId: 77, answer: '带编号的回答', citations: [] },
          },
          {
            question: '旧消息问题',
            reply: { sessionId: 'recent', answer: '旧消息回答', citations: [] },
          },
          {
            question: '空编号问题',
            reply: { sessionId: 'recent', messageId: null, answer: '空编号回答', citations: [] },
          },
        ],
        failed: false,
      },
    });
    render(
      <AssistantPanel
        assistant={assistant}
        headingId="assistant-heading"
        contextTitle="计算机网络"
        headerActions={<button type="button">关闭</button>}
        onSelect={assistant.select}
        onNavigate={vi.fn()}
      />,
    );

    expect(screen.getByText('旧消息回答')).toBeVisible();
    expect(screen.getByText('空编号回答')).toBeVisible();
    const branchButton = screen.getByRole('button', { name: '从这里分支对话' });
    expect(branchButton).toBeVisible();
    fireEvent.click(branchButton);
    expect(assistant.branchFromMessage).toHaveBeenCalledWith(77);
  });

  it('流式回答或分支进行中禁用分支按钮', () => {
    const assistant = makeState({
      live: { question: '正在问', answer: '正在答', tools: [] },
      branching: true,
      active: {
        sessionId: 'recent',
        runId: 'run-1',
        runTitle: '计算机网络',
        exchanges: [{
          question: '带编号的问题',
          reply: { sessionId: 'recent', messageId: 77, answer: '带编号的回答', citations: [] },
        }],
        failed: false,
      },
    });
    render(
      <AssistantPanel
        assistant={assistant}
        headingId="assistant-heading"
        contextTitle="计算机网络"
        headerActions={<button type="button">关闭</button>}
        onSelect={assistant.select}
        onNavigate={vi.fn()}
      />,
    );

    expect(screen.getByRole('button', { name: '从这里分支对话' })).toBeDisabled();
  });

  it('点击分支按钮后只展示分支消息，并可在会话中切换回父对话', async () => {
    vi.mocked(listConversations).mockResolvedValue([parentSummary]);
    vi.mocked(getConversation).mockImplementation(async (sessionId) => sessionId === 'child' ? childDetail : parentDetail);
    vi.mocked(branchConversation).mockResolvedValue(childDetail);
    const onSessionChanged = vi.fn();

    render(<BranchHarness onSessionChanged={onSessionChanged} />);

    expect(await screen.findByText('父回答一')).toBeVisible();
    expect(screen.getByText('父回答二')).toBeVisible();
    const branchButtons = screen.getAllByRole('button', { name: '从这里分支对话' });
    expect(branchButtons).toHaveLength(2);

    fireEvent.click(branchButtons[0]);

    await waitFor(() => {
      expect(branchConversation).toHaveBeenCalledWith('parent', 12, 'run-1');
    });
    expect(await screen.findByText('分支子对话')).toHaveClass('assistant-branch-badge');
    expect(screen.getByText('父问题一')).toBeVisible();
    expect(screen.getByText('父回答一')).toBeVisible();
    expect(screen.queryByText('父问题二')).not.toBeInTheDocument();
    expect(screen.queryByText('父回答二')).not.toBeInTheDocument();
    expect(onSessionChanged).toHaveBeenCalledWith('child');
    expect(toast).toHaveBeenCalledWith('已从该消息创建分支对话。', 'success');

    fireEvent.click(screen.getByRole('button', { name: '历史会话' }));
    expect(screen.getByRole('option', { name: /分支子对话.*父对话（2 条消息）/ })).toBeVisible();
    const parentOption = screen.getByRole('option', { name: '父对话（4 条消息）' });
    fireEvent.click(parentOption);

    expect(await screen.findByText('父问题二')).toBeVisible();
    expect(screen.getByText('父回答二')).toBeVisible();
    expect(screen.queryByText('分支子对话')).not.toBeInTheDocument();
  });

  it('分支接口失败时提示错误并保留当前对话', async () => {
    vi.mocked(listConversations).mockResolvedValue([parentSummary]);
    vi.mocked(getConversation).mockResolvedValue(parentDetail);
    vi.mocked(branchConversation).mockRejectedValue(new ApiError('无法创建分支对话。', 500));
    const onSessionChanged = vi.fn();

    render(<BranchHarness onSessionChanged={onSessionChanged} />);

    await screen.findByText('父回答一');
    const branchButton = screen.getAllByRole('button', { name: '从这里分支对话' })[0];
    fireEvent.click(branchButton);

    expect(await screen.findByRole('alert')).toHaveTextContent('无法创建分支对话。');
    expect(toast).toHaveBeenCalledWith('无法创建分支对话。', 'error');
    expect(screen.getByText('父问题二')).toBeVisible();
    expect(screen.getByText('父回答二')).toBeVisible();
    expect(screen.queryByText('分支子对话')).not.toBeInTheDocument();
    expect(onSessionChanged).not.toHaveBeenCalled();
    expect(branchButton).not.toBeDisabled();
  });
});
