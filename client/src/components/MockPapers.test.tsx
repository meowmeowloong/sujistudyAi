// @vitest-environment jsdom
import '@testing-library/jest-dom/vitest';
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { generatePaper, getDiagnosis, getPapers, submitAttempt } from '../api';
import type { Diagnosis, MockQuestion, PaperPair } from '../api';
import MockPapers from './MockPapers';

vi.mock('../api', async (importOriginal) => ({
  ...await importOriginal<typeof import('../api')>(),
  generatePaper: vi.fn(),
  getDiagnosis: vi.fn(),
  getPapers: vi.fn(),
  submitAttempt: vi.fn(),
}));

vi.mock('./Toast', () => ({ useToast: () => vi.fn() }));

function makePaper(answerId: number, name: string): PaperPair {
  const questions: MockQuestion[] = [
    {
      questionNo: 1, questionType: '单选', stem: `${name}单选题`, options: ['A. **可靠连接**', 'B. 超时'],
      answer: 'A', steps: '依据传输层协议。', source: null,
    },
    {
      questionNo: 2, questionType: '简答', stem: `${name}简答题`, options: null,
      answer: '缓存会减少重复传输。', steps: '先检查**缓存状态**。', source: null,
    },
  ];
  return {
    answer: { id: answerId, description: null, variant: 'ANSWER', questions },
    blank: {
      id: answerId + 1, description: null, variant: 'BLANK',
      questions: questions.map((question) => ({ ...question, answer: null, steps: null })),
    },
  };
}

const diagnosis: Diagnosis = {
  attemptId: 1, createdAt: '2026-12-01T20:15:00', total: 2, correct: 1, accuracy: 0.5,
  questions: [
    { questionNo: 1, pointName: 'TCP', correct: true, reasoning: '选项正确' },
    { questionNo: 2, pointName: '缓存', correct: false, reasoning: '解释不完整' },
  ],
  points: [{ pointName: '缓存', total: 1, wrong: 1, accuracy: 0, weak: true, frequent: false }],
};

function paperProps() {
  return { runId: 'run-1', active: true, onOpenSettings: vi.fn(), onGenerationSettled: vi.fn() };
}

async function openBlankPaper() {
  fireEvent.click(await screen.findByRole('button', { name: '留白作答' }));
}

async function submitKnownDraft() {
  await openBlankPaper();
  fireEvent.click(screen.getByRole('radio', { name: /可靠连接/ }));
  fireEvent.change(screen.getByRole('textbox', { name: '第 2 题作答' }), { target: { value: '刷新前的作答' } });
  fireEvent.click(screen.getByRole('button', { name: '提交作答' }));
  await screen.findByRole('button', { name: '只看错题' });
}

beforeEach(() => {
  window.sessionStorage.clear();
  vi.mocked(getPapers).mockResolvedValue(makePaper(10, '第一份'));
  vi.mocked(getDiagnosis).mockResolvedValue(diagnosis);
  vi.mocked(submitAttempt).mockResolvedValue(diagnosis);
});

afterEach(() => {
  cleanup();
  vi.resetAllMocks();
});

describe('MockPapers', () => {
  it('保留切换后的草稿并显示进度，按题号把焦点移动到对应题目', async () => {
    const props = paperProps();
    const { rerender } = render(<MockPapers {...props} />);
    await openBlankPaper();

    expect(screen.getByRole('progressbar', { name: '作答进度' })).toHaveAttribute('value', '0');
    expect(screen.getByRole('button', { name: '第 1 题，未答' })).toBeVisible();
    fireEvent.click(screen.getByRole('radio', { name: /可靠连接/ }));
    fireEvent.change(screen.getByRole('textbox', { name: '第 2 题作答' }), { target: { value: '   ' } });
    expect(screen.getByRole('progressbar')).toHaveAttribute('value', '1');
    expect(screen.getByRole('button', { name: '第 1 题，已答' })).toBeVisible();

    const jump = screen.getByRole('button', { name: '第 2 题，未答' });
    fireEvent.click(jump);
    expect(screen.getByRole('article', { name: '第 2 题' })).toHaveFocus();
    fireEvent.change(screen.getByRole('textbox', { name: '第 2 题作答' }), { target: { value: '我的作答' } });
    expect(screen.getByRole('progressbar')).toHaveAttribute('value', '2');

    fireEvent.click(screen.getByRole('button', { name: '附答案' }));
    fireEvent.click(screen.getByRole('button', { name: '留白作答' }));
    rerender(<MockPapers {...props} active={false} />);
    rerender(<MockPapers {...props} />);
    expect(screen.getByRole('textbox', { name: '第 2 题作答' })).toHaveValue('我的作答');
    expect(screen.getByRole('radio', { name: /可靠连接/ })).toBeChecked();
  });

  it('仅将本次提交的判分用于题卡，能查看错题解析，编辑后清除过时判分', async () => {
    render(<MockPapers {...paperProps()} />);
    await openBlankPaper();

    expect(await screen.findByRole('heading', { name: '最近一次提交' })).toBeVisible();
    expect(screen.queryByRole('button', { name: '只看错题' })).toBeNull();
    fireEvent.click(screen.getByRole('radio', { name: /可靠连接/ }));
    fireEvent.change(screen.getByRole('textbox', { name: '第 2 题作答' }), { target: { value: '错误作答' } });
    fireEvent.click(screen.getByRole('button', { name: '提交作答' }));

    const wrongFilter = await screen.findByRole('button', { name: '只看错题' });
    expect(submitAttempt).toHaveBeenCalledWith('run-1', 11, [
      { questionNo: 1, answer: 'A' }, { questionNo: 2, answer: '错误作答' },
    ]);
    expect(screen.getByRole('button', { name: '第 1 题，答对' })).toBeVisible();
    expect(screen.getByRole('button', { name: '第 2 题，答错' })).toBeVisible();
    fireEvent.click(wrongFilter);
    expect(screen.queryByRole('article', { name: '第 1 题' })).toBeNull();
    const review = screen.getByText('查看参考答案与步骤');
    fireEvent.click(review);
    expect(review.parentElement).toHaveAttribute('open');
    expect(screen.getByText('缓存状态').tagName).toBe('STRONG');

    fireEvent.click(screen.getByRole('button', { name: '第 1 题，答对' }));
    expect(screen.getByRole('article', { name: '第 1 题' })).toHaveFocus();
    fireEvent.click(wrongFilter);
    fireEvent.change(screen.getByRole('textbox', { name: '第 2 题作答' }), { target: { value: '修改后作答' } });
    expect(screen.queryByRole('button', { name: '只看错题' })).toBeNull();
    expect(screen.getByRole('article', { name: '第 1 题' })).toBeVisible();
    expect(screen.getByRole('button', { name: '第 2 题，已答' })).toBeVisible();
    expect(screen.getByRole('heading', { name: '最近一次提交' })).toBeVisible();
  });

  it('生成题号相同的新卷时清空答卷状态并保留历史诊断', async () => {
    vi.mocked(generatePaper).mockResolvedValue(makePaper(20, '第二份'));
    render(<MockPapers {...paperProps()} />);
    await openBlankPaper();
    fireEvent.click(screen.getByRole('radio', { name: /可靠连接/ }));
    fireEvent.click(screen.getByRole('button', { name: '提交作答' }));
    await screen.findByRole('button', { name: '只看错题' });

    fireEvent.click(screen.getByRole('button', { name: '生成模拟卷' }));
    await screen.findByText('第二份单选题');
    await openBlankPaper();
    expect(screen.getByRole('progressbar')).toHaveAttribute('value', '0');
    expect(screen.getByRole('button', { name: '第 1 题，未答' })).toBeVisible();
    expect(screen.queryByRole('button', { name: '只看错题' })).toBeNull();
    expect(screen.getByRole('heading', { name: '最近一次提交' })).toBeVisible();
  });

  it('重新挂载时按同一次提交和同一份留白卷恢复作答与逐题判分', async () => {
    const props = paperProps();
    const previous = render(<MockPapers {...props} />);
    await submitKnownDraft();
    previous.unmount();

    render(<MockPapers {...props} />);
    await openBlankPaper();
    expect(await screen.findByRole('button', { name: '第 1 题，答对' })).toBeVisible();
    expect(screen.getByRole('button', { name: '第 2 题，答错' })).toBeVisible();
    expect(screen.getByRole('radio', { name: /可靠连接/ })).toBeChecked();
    expect(screen.getByRole('textbox', { name: '第 2 题作答' })).toHaveValue('刷新前的作答');
    expect(screen.getByRole('progressbar')).toHaveAttribute('value', '2');
    expect(submitAttempt).toHaveBeenCalledOnce();
  });

  it.each([
    { label: '留白卷编号变化', answerId: 20, attemptId: diagnosis.attemptId },
    { label: '最近一次提交编号变化', answerId: 10, attemptId: diagnosis.attemptId + 1 },
  ])('$label 时重新挂载只恢复历史摘要', async ({ answerId, attemptId }) => {
    const props = paperProps();
    const previous = render(<MockPapers {...props} />);
    await submitKnownDraft();
    previous.unmount();

    vi.mocked(getPapers).mockResolvedValue(makePaper(answerId, '当前'));
    vi.mocked(getDiagnosis).mockResolvedValue({ ...diagnosis, attemptId });
    render(<MockPapers {...props} />);
    await openBlankPaper();
    expect(await screen.findByRole('heading', { name: '最近一次提交' })).toBeVisible();
    expect(screen.getByRole('button', { name: '第 1 题，未答' })).toBeVisible();
    expect(screen.getByRole('textbox', { name: '第 2 题作答' })).toHaveValue('');
    expect(screen.queryByRole('button', { name: '只看错题' })).toBeNull();
  });

  it('延迟返回的历史诊断保留已经编辑的新草稿', async () => {
    const props = paperProps();
    const previous = render(<MockPapers {...props} />);
    await submitKnownDraft();
    previous.unmount();

    let resolveDiagnosis!: (result: Diagnosis) => void;
    const pendingDiagnosis = new Promise<Diagnosis>((resolve) => { resolveDiagnosis = resolve; });
    vi.mocked(getDiagnosis).mockReturnValue(pendingDiagnosis);
    render(<MockPapers {...props} />);
    await openBlankPaper();
    fireEvent.change(screen.getByRole('textbox', { name: '第 2 题作答' }), { target: { value: '刚写的新草稿' } });
    await act(async () => { resolveDiagnosis(diagnosis); });

    expect(screen.getByRole('heading', { name: '最近一次提交' })).toBeVisible();
    expect(screen.getByRole('textbox', { name: '第 2 题作答' })).toHaveValue('刚写的新草稿');
    expect(screen.getByRole('button', { name: '第 2 题，已答' })).toBeVisible();
    expect(screen.queryByRole('button', { name: '只看错题' })).toBeNull();
  });

  it('会话存储不可用时仍可提交并显示判分', async () => {
    const unavailable = vi.spyOn(window, 'sessionStorage', 'get').mockImplementation(() => {
      throw new DOMException('Storage unavailable', 'SecurityError');
    });
    try {
      render(<MockPapers {...paperProps()} />);
      await submitKnownDraft();
      expect(screen.getByRole('button', { name: '第 1 题，答对' })).toBeVisible();
      expect(screen.queryByRole('alert')).toBeNull();
    } finally {
      unavailable.mockRestore();
    }
  });
});
