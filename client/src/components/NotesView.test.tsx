// @vitest-environment jsdom
import '@testing-library/jest-dom/vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError, supplementPoint } from '../api';
import type { PackEvidence, PackView } from '../api';
import NotesView from './NotesView';

vi.mock('../api', async (importOriginal) => ({
  ...await importOriginal<typeof import('../api')>(),
  supplementPoint: vi.fn(),
}));

vi.mock('./Toast', () => ({ useToast: () => vi.fn() }));

const evidence: PackEvidence = {
  id: 7, pointId: 11, evType: 'SLIDE', locatorJson: '{"materialId":3,"page":2}',
  snippet: '三次握手的用途', status: 'DONE', reason: null,
};

const pack: PackView = {
  pack: { id: 1, runId: 'run-1', title: '计算机网络', status: 'DONE', structureJson: null },
  points: [
    {
      point: {
        id: 11, packId: 1, section: '传输层', pointName: 'TCP 握手',
        conclusion: '建立**可靠连接**。', status: 'DONE', orderIndex: 1,
      },
      evidences: [evidence],
    },
    {
      point: {
        id: 12, packId: 1, section: '应用层', pointName: 'HTTP 缓存',
        conclusion: '减少重复传输。', status: 'PENDING_CONFIRM', orderIndex: 2,
      },
      evidences: [],
    },
  ],
  quickRefs: [],
  contrasts: [],
  supplements: [],
};

function noteProps() {
  return {
    pack, active: true, preview: null, citation: null,
    onPreview: vi.fn(), onAsk: vi.fn(), onOpenSettings: vi.fn(), onQuotaChanged: vi.fn(),
  };
}

afterEach(() => {
  cleanup();
  vi.resetAllMocks();
});

describe('NotesView', () => {
  it('按状态与正文关键词筛选，同时更新章节目录', () => {
    render(<NotesView {...noteProps()} />);

    expect(screen.getByText('可靠连接').tagName).toBe('STRONG');
    fireEvent.click(screen.getByRole('button', { name: '传输层' }));
    expect(screen.getByRole('heading', { name: '传输层' })).toHaveFocus();

    fireEvent.click(screen.getByRole('button', { name: '待确认' }));
    expect(screen.queryByRole('article', { name: 'TCP 握手' })).toBeNull();
    expect(screen.queryByRole('button', { name: '传输层' })).toBeNull();
    expect(screen.getByRole('article', { name: 'HTTP 缓存' })).toBeVisible();

    fireEvent.change(screen.getByRole('searchbox'), { target: { value: '可靠连接' } });
    expect(screen.getByText('没有符合条件的考点。')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '全部' }));
    expect(screen.getByRole('article', { name: 'TCP 握手' })).toBeVisible();
    expect(screen.queryByRole('article', { name: 'HTTP 缓存' })).toBeNull();
  });

  it('接受助手引用并定位到被筛掉的考点，切换工作区后保留选中的标签', () => {
    const props = noteProps();
    const { rerender } = render(<NotesView {...props} />);
    fireEvent.click(screen.getByRole('button', { name: '确定' }));
    fireEvent.change(screen.getByRole('searchbox'), { target: { value: '握手' } });
    fireEvent.click(screen.getByRole('button', { name: '速查表' }));

    const citation = { pointId: 12 };
    rerender(<NotesView {...props} citation={citation} />);
    expect(screen.getByRole('button', { name: '笔记' })).toHaveAttribute('aria-pressed', 'true');
    expect(screen.getByRole('article', { name: 'HTTP 缓存' })).toHaveFocus();
    expect(screen.getByRole('searchbox')).toHaveValue('');
    expect(screen.getByRole('button', { name: '全部' })).toHaveAttribute('aria-pressed', 'true');

    fireEvent.click(screen.getByRole('button', { name: '证据' }));
    rerender(<NotesView {...props} citation={citation} active={false} />);
    rerender(<NotesView {...props} citation={citation} />);
    expect(screen.getByRole('button', { name: '证据' })).toHaveAttribute('aria-pressed', 'true');
  });

  it('把具体考点传给助手，并保留原来的出处跳转', () => {
    const props = noteProps();
    const { rerender } = render(<NotesView {...props} />);

    fireEvent.click(screen.getByRole('button', { name: '问 AI：TCP 握手' }));
    expect(props.onAsk).toHaveBeenCalledWith(expect.stringContaining('TCP 握手'));

    const source = screen.getByRole('button', { name: /课件/ });
    fireEvent.click(source);
    expect(props.onPreview).toHaveBeenCalledWith(evidence, 'TCP 握手');
    rerender(<NotesView {...props} preview={evidence} />);
    expect(source).toHaveAttribute('aria-pressed', 'true');
  });

  it('补充考点遭遇额度限制时保留设置入口', async () => {
    vi.mocked(supplementPoint).mockRejectedValue(new ApiError('今日额度已用完。', 429, 'QUOTA_EXHAUSTED'));
    const props = noteProps();
    render(<NotesView {...props} />);

    fireEvent.click(screen.getByRole('button', { name: 'AI 用已学知识补充' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('今日额度已用完。');
    fireEvent.click(screen.getByRole('button', { name: '打开设置' }));
    expect(supplementPoint).toHaveBeenCalledWith('run-1', 12, 'MODEL_KNOWLEDGE', expect.any(AbortSignal));
    expect(props.onOpenSettings).toHaveBeenCalledOnce();
    expect(props.onQuotaChanged).toHaveBeenCalledOnce();
  });
});
