// @vitest-environment jsdom
import '@testing-library/jest-dom/vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError, generateQuestionVariant, getDiagnosis, getPaperGeneration, getPapers, startPaperGeneration, submitAttempt } from '../api';
import type { Diagnosis, MockQuestion, PaperJobView, PaperPair, VariantQuestionView } from '../api';
import MockPapers from './MockPapers';

vi.mock('../api', async (importOriginal) => ({
  ...await importOriginal<typeof import('../api')>(),
  startPaperGeneration: vi.fn(),
  getPaperGeneration: vi.fn(),
  getDiagnosis: vi.fn(),
  getPapers: vi.fn(),
  submitAttempt: vi.fn(),
  generateQuestionVariant: vi.fn(),
}));

vi.mock('./Toast', () => {
  const toast = vi.fn();
  return { useToast: () => toast };
});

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

const wrongDiagnosis: Diagnosis = {
  attemptId: 2, createdAt: '2026-12-01T20:20:00', total: 2, correct: 0, accuracy: 0,
  questions: [
    { questionNo: 1, pointName: 'TCP', correct: false, reasoning: '选项错误' },
    { questionNo: 2, pointName: '缓存', correct: false, reasoning: '解释不完整' },
  ],
  points: [
    { pointName: 'TCP', total: 1, wrong: 1, accuracy: 0, weak: true, frequent: false },
    { pointName: '缓存', total: 1, wrong: 1, accuracy: 0, weak: true, frequent: false },
  ],
};

function paperProps() {
  return { runId: 'run-1', active: true, onOpenSettings: vi.fn(), onGenerationSettled: vi.fn() };
}

function paperJob(fields: Partial<PaperJobView> = {}): PaperJobView {
  return {
    status: 'RUNNING', stage: 'GENERATING', percent: 25, elapsedMs: 0, estimatedMs: 75_000,
    error: null, papers: null, ...fields,
  };
}

function finishedJob(papers = makePaper(20, '第二份')) {
  return paperJob({ status: 'DONE', stage: 'DONE', percent: 100, papers });
}

async function clickGenerate() {
  await act(async () => {
    fireEvent.click(screen.getByRole('button', { name: '生成模拟卷' }));
  });
}

async function pollGeneration() {
  await act(async () => { await vi.advanceTimersByTimeAsync(1500); });
}

async function openBlankPaper() {
  fireEvent.click(await screen.findByRole('button', { name: '留白作答' }));
}

async function submitWrongObjective() {
  await openBlankPaper();
  fireEvent.click(screen.getByRole('radio', { name: /超时/ }));
  fireEvent.change(screen.getByRole('textbox', { name: '第 2 题作答' }), { target: { value: '不会' } });
  vi.mocked(submitAttempt).mockResolvedValueOnce(wrongDiagnosis);
  fireEvent.click(screen.getByRole('button', { name: '提交作答' }));
  await screen.findByRole('button', { name: '只看错题' });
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
  vi.mocked(startPaperGeneration).mockResolvedValue({ jobId: 'job-1', estimatedMs: 75_000 });
});

afterEach(() => {
  cleanup();
  vi.useRealTimers();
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
    vi.mocked(getPaperGeneration).mockResolvedValue(finishedJob());
    render(<MockPapers {...paperProps()} />);
    await openBlankPaper();
    fireEvent.click(screen.getByRole('radio', { name: /可靠连接/ }));
    fireEvent.click(screen.getByRole('button', { name: '提交作答' }));
    await screen.findByRole('button', { name: '只看错题' });

    vi.useFakeTimers();
    await clickGenerate();
    expect(screen.getByRole('article', { name: '第 1 题' })).toHaveTextContent('第一份单选题');
    await pollGeneration();
    vi.useRealTimers();
    await screen.findByText('第二份单选题');
    await openBlankPaper();
    expect(screen.getByRole('progressbar')).toHaveAttribute('value', '0');
    expect(screen.getByRole('button', { name: '第 1 题，未答' })).toBeVisible();
    expect(screen.queryByRole('button', { name: '只看错题' })).toBeNull();
    expect(screen.getByRole('heading', { name: '最近一次提交' })).toBeVisible();
  });

  it('首次生成显示准备阶段并随轮询更新阶段、百分比和预计剩余时间', async () => {
    vi.mocked(getPapers).mockRejectedValue(new ApiError('尚未生成模拟卷', 400));
    vi.mocked(getPaperGeneration)
      .mockResolvedValueOnce(paperJob({ stage: 'SELECTING', percent: 20, elapsedMs: 12_000, estimatedMs: 60_000 }))
      .mockResolvedValueOnce(paperJob({ percent: 85, elapsedMs: 25_500, estimatedMs: 60_000 }))
      .mockResolvedValueOnce(finishedJob());
    const props = paperProps();
    render(<MockPapers {...props} />);
    await screen.findByText('还没有模拟卷。');
    fireEvent.change(screen.getByRole('textbox', { name: '出题要求（选填）' }), { target: { value: ' TCP ' } });

    vi.useFakeTimers();
    await clickGenerate();
    const meter = screen.getByRole('progressbar', { name: '模拟卷生成进度' });
    expect(startPaperGeneration).toHaveBeenCalledWith('run-1', 'TCP');
    expect(screen.getByText('准备中 · 5%')).toBeVisible();
    expect(meter).toHaveAttribute('value', '5');
    expect(screen.queryByText('正在生成模拟卷…')).toBeNull();

    await pollGeneration();
    expect(screen.getByText('筛选考点 · 20%')).toBeVisible();
    expect(meter).toHaveAttribute('value', '20');
    expect(screen.getByRole('status')).toHaveTextContent('已用 12 秒 · 预计还需 48 秒');

    await pollGeneration();
    expect(screen.getByText('生成题目 · 85%')).toBeVisible();
    expect(meter).toHaveAttribute('value', '85');
    expect(screen.getByRole('status')).toHaveTextContent('已用 26 秒 · 预计还需 35 秒');

    await pollGeneration();
    expect(screen.getByText('第二份单选题')).toBeVisible();
    expect(meter).not.toBeInTheDocument();
    expect(props.onGenerationSettled).toHaveBeenCalledOnce();
    await pollGeneration();
    expect(getPaperGeneration).toHaveBeenCalledTimes(3);
  });

  it('超过预计时间时提示仍在生成，继续等待结果', async () => {
    vi.mocked(getPaperGeneration)
      .mockResolvedValueOnce(paperJob({ elapsedMs: 76_000 }))
      .mockResolvedValueOnce(finishedJob());
    render(<MockPapers {...paperProps()} />);
    await screen.findByText('第一份单选题');

    vi.useFakeTimers();
    await clickGenerate();
    await pollGeneration();
    expect(screen.getByRole('status')).toHaveTextContent('已用 76 秒 · 已超出预计时间，仍在生成');

    await pollGeneration();
    expect(screen.getByText('第二份单选题')).toBeVisible();
  });

  it('轮询收到 404 时提示重新生成并结束轮询', async () => {
    vi.mocked(getPaperGeneration).mockRejectedValue(new ApiError('生成任务不存在', 404));
    render(<MockPapers {...paperProps()} />);
    await screen.findByText('第一份单选题');

    vi.useFakeTimers();
    await clickGenerate();
    await pollGeneration();
    expect(screen.getByRole('alert')).toHaveTextContent('生成任务已失效，请重新生成');
    expect(screen.getByRole('button', { name: '生成模拟卷' })).toBeEnabled();
    await pollGeneration();
    expect(getPaperGeneration).toHaveBeenCalledOnce();
  });

  it('将任务失败原因显示在现有错误提示里', async () => {
    vi.mocked(getPaperGeneration).mockResolvedValue(paperJob({
      status: 'FAILED', stage: 'PREPARING', percent: 5, error: '正在生成模拟卷，请稍候',
    }));
    render(<MockPapers {...paperProps()} />);
    await screen.findByText('第一份单选题');

    vi.useFakeTimers();
    await clickGenerate();
    await pollGeneration();
    expect(screen.getByRole('alert')).toHaveTextContent('正在生成模拟卷，请稍候');
    expect(screen.getByText('第一份单选题')).toBeVisible();
    expect(screen.queryByRole('progressbar', { name: '模拟卷生成进度' })).toBeNull();
  });

  it('切出页签时中止请求，切回时继续查询同一任务，卸载时再次中止', async () => {
    let resolveHiddenPoll!: (result: PaperJobView) => void;
    const hiddenPoll = new Promise<PaperJobView>((resolve) => { resolveHiddenPoll = resolve; });
    vi.mocked(getPaperGeneration).mockReturnValueOnce(hiddenPoll)
      .mockReturnValueOnce(new Promise<PaperJobView>(() => {}));
    const props = paperProps();
    const { rerender, unmount } = render(<MockPapers {...props} />);
    await screen.findByText('第一份单选题');

    vi.useFakeTimers();
    await clickGenerate();
    await pollGeneration();
    const firstSignal = vi.mocked(getPaperGeneration).mock.calls[0][2];
    expect(firstSignal?.aborted).toBe(false);
    rerender(<MockPapers {...props} active={false} />);
    expect(firstSignal?.aborted).toBe(true);
    await act(async () => { resolveHiddenPoll(finishedJob()); });
    await pollGeneration();
    expect(getPaperGeneration).toHaveBeenCalledOnce();
    expect(props.onGenerationSettled).not.toHaveBeenCalled();

    rerender(<MockPapers {...props} />);
    await pollGeneration();
    expect(screen.getByText('第一份单选题')).toBeVisible();
    expect(getPaperGeneration).toHaveBeenLastCalledWith('run-1', 'job-1', expect.any(AbortSignal));
    const resumedSignal = vi.mocked(getPaperGeneration).mock.calls[1][2];
    expect(resumedSignal?.aborted).toBe(false);
    unmount();
    expect(resumedSignal?.aborted).toBe(true);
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

  it('错题可一键生成变式题、核对答案并继续再练一题', async () => {
    const firstVariant: VariantQuestionView = {
      variantOfQuestionNo: 1, questionType: '单选', stem: '变式题干：TCP 为什么需要 **三次握手**？',
      options: ['A. 同步序列号', 'B. 压缩数据'], answer: 'A', steps: '第一步：**SYN**。', source: null,
    };
    const secondVariant: VariantQuestionView = {
      variantOfQuestionNo: 1, questionType: '单选', stem: '变式题干二：第三次握手的作用？',
      options: ['A. 确认接收', 'B. 关闭连接'], answer: 'A', steps: '发送 **ACK**。', source: null,
    };
    let resolveVariant!: (value: VariantQuestionView) => void;
    const pendingVariant = new Promise<VariantQuestionView>((resolve) => { resolveVariant = resolve; });
    vi.mocked(generateQuestionVariant).mockReturnValueOnce(pendingVariant).mockResolvedValueOnce(secondVariant);
    const props = paperProps();
    render(<MockPapers {...props} />);
    await submitWrongObjective();

    const card = screen.getByRole('article', { name: '第 1 题' });
    fireEvent.click(within(card).getByRole('button', { name: '一键出变式题重练' }));
    expect(generateQuestionVariant).toHaveBeenCalledWith('run-1', 11, 1, []);
    expect(within(card).getByRole('status')).toHaveTextContent('正在生成变式题…');

    await act(async () => { resolveVariant(firstVariant); });
    const variantCard = await within(card).findByRole('region', { name: '变式题重练' });
    expect(within(variantCard).getByText('单选')).toBeVisible();
    expect(within(variantCard).getByText(/变式题干：TCP 为什么需要/)).toBeVisible();
    expect(within(variantCard).getByText('三次握手')).toBeVisible();
    expect(props.onGenerationSettled).toHaveBeenCalledTimes(1);

    fireEvent.click(within(variantCard).getByRole('radio', { name: /同步序列号/ }));
    fireEvent.click(within(variantCard).getByRole('button', { name: '核对答案' }));
    expect(within(variantCard).getByText('回答正确')).toBeVisible();
    expect(within(variantCard).getByText('参考答案')).toBeVisible();
    expect(within(variantCard).getByText('解题步骤')).toBeVisible();
    expect(within(variantCard).getByText('SYN')).toBeVisible();

    fireEvent.click(within(variantCard).getByRole('radio', { name: /压缩数据/ }));
    expect(within(variantCard).queryByText('回答正确')).toBeNull();
    fireEvent.click(within(variantCard).getByRole('button', { name: '核对答案' }));
    expect(within(variantCard).getByText('对照解析巩固')).toBeVisible();

    fireEvent.click(within(variantCard).getByRole('button', { name: '再练一题' }));
    await waitFor(() => expect(generateQuestionVariant).toHaveBeenLastCalledWith('run-1', 11, 1, [firstVariant.stem]));
    expect(await within(card).findByText(/变式题干二：第三次握手的作用/)).toBeVisible();
    expect(props.onGenerationSettled).toHaveBeenCalledTimes(2);
    expect(within(card).queryByText('对照解析巩固')).toBeNull();
  });

  it('简答题变式使用文本作答并核对参考答案与解析', async () => {
    const variant: VariantQuestionView = {
      variantOfQuestionNo: 2, questionType: '简答', stem: '变式简答：说明 HTTP 缓存的作用。',
      options: null, answer: '减少重复传输。', steps: '先说明缓存命中。', source: null,
    };
    vi.mocked(generateQuestionVariant).mockResolvedValue(variant);
    render(<MockPapers {...paperProps()} />);
    await submitWrongObjective();

    const card = screen.getByRole('article', { name: '第 2 题' });
    fireEvent.click(within(card).getByRole('button', { name: '一键出变式题重练' }));
    const variantCard = await within(card).findByRole('region', { name: '变式题重练' });
    expect(within(variantCard).getByText(/变式简答：说明 HTTP 缓存的作用/)).toBeVisible();
    fireEvent.change(within(variantCard).getByRole('textbox', { name: '变式题作答' }), {
      target: { value: '减少重复传输。' },
    });
    fireEvent.click(within(variantCard).getByRole('button', { name: '核对答案' }));
    expect(within(variantCard).getByText('参考答案')).toBeVisible();
    expect(within(variantCard).getByText('先说明缓存命中。')).toBeVisible();
    expect(within(variantCard).queryByText('回答正确')).toBeNull();
  });

  it('生成变式题遇到额度限制时提示并可打开设置', async () => {
    vi.mocked(generateQuestionVariant).mockRejectedValue(
      new ApiError('今日额度已用完。', 429, 'QUOTA_EXHAUSTED'),
    );
    const props = paperProps();
    render(<MockPapers {...props} />);
    await submitWrongObjective();

    const card = screen.getByRole('article', { name: '第 2 题' });
    fireEvent.click(within(card).getByRole('button', { name: '一键出变式题重练' }));
    expect(await within(card).findByRole('alert')).toHaveTextContent('今日额度已用完。');
    expect(within(card).getByRole('button', { name: '打开设置' })).toBeVisible();
    fireEvent.click(within(card).getByRole('button', { name: '打开设置' }));
    expect(props.onOpenSettings).toHaveBeenCalledOnce();
    expect(props.onGenerationSettled).toHaveBeenCalledOnce();
    expect(within(card).queryByRole('region', { name: '变式题重练' })).toBeNull();
  });
});
