import { render, screen, within } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import RunProgress from './RunProgress';

describe('生成步骤', () => {
  it('在队列中等待，任务运行后显示实际耗时和正在执行的步骤', () => {
    const run = { runId: 'run-id', status: 'PENDING', attempts: 0 };
    const { rerender } = render(<RunProgress busy run={{ run, steps: [] }} />);
    expect(screen.getByRole('status')).toHaveTextContent('排队中');
    expect(screen.getByRole('progressbar', { name: '生成进度' })).toHaveAttribute('value', '0');

    rerender(<RunProgress busy run={{
      run: { ...run, status: 'RUNNING', attempts: 1 },
      steps: [{ stepIndex: 0, role: 'PLANNER', status: 'SUCCESS', durationMs: 1250 }],
    }} />);
    expect(screen.getByRole('progressbar', { name: '生成进度' })).toHaveAttribute('value', '1');
    expect(screen.getByText('1.25 秒')).toBeInTheDocument();
    const currentStep = screen.getByText('提取材料').closest('li')!;
    expect(currentStep).toHaveAttribute('aria-current', 'step');
    expect(within(currentStep).getByText('进行中')).toBeInTheDocument();
  });

  it('保留重复执行的步骤和失败原因', () => {
    render(<RunProgress busy={false} run={{
      run: { runId: 'run-id', status: 'FAILED', attempts: 1, failedRole: 'WRITER' },
      steps: [
        { stepIndex: 3, role: 'WRITER', status: 'SUCCESS', durationMs: 1000 },
        { stepIndex: 4, role: 'CRITIC', status: 'SUCCESS', durationMs: 900 },
        { stepIndex: 5, role: 'WRITER', status: 'FAILED', durationMs: 1200, errorMessage: '生成服务超时' },
      ],
    }} />);
    expect(screen.getByRole('status')).toHaveTextContent('生成失败');
    expect(screen.getAllByText('撰写笔记')).toHaveLength(2);
    expect(screen.getByText('生成服务超时')).toBeInTheDocument();
  });

  it('展示重试轮次、Token、模型、降级标记与可折叠脱敏 Prompt 片段', () => {
    render(<RunProgress busy={false} run={{
      run: { runId: 'run-id', status: 'RUNNING', attempts: 2 },
      totalTokenUsage: 1200,
      tokenSoftBudget: 1000,
      tokenSoftBudgetExceeded: true,
      steps: [
        {
          id: 1, stepIndex: 0, role: 'PLANNER', status: 'SUCCESS', durationMs: 2000,
          attempt: 2, tokenUsage: 420, modelName: 'gpt-primary', fallbackUsed: false,
          promptSnippet: '脱敏后的 Prompt 内容',
        },
        {
          id: 2, stepIndex: 3, role: 'WRITER', status: 'FAILED', durationMs: 3000,
          attempt: 2, tokenUsage: 780, modelName: 'backup-model', fallbackUsed: true,
          promptSnippet: '重试后的 Prompt', errorMessage: '上游限流 429', errorType: 'TRANSIENT',
        },
      ],
    }} />);

    expect(screen.getByText(/累计 Token 1200/)).toBeInTheDocument();
    expect(screen.getByText('超出软预算')).toBeInTheDocument();
    expect(screen.getAllByText('第 2 次尝试')).toHaveLength(2);
    expect(screen.getByText('Token 420')).toBeInTheDocument();
    expect(screen.getByText('Token 780')).toBeInTheDocument();
    expect(screen.getByText('gpt-primary')).toBeInTheDocument();
    expect(screen.getByText('backup-model')).toBeInTheDocument();
    expect(screen.getByText('已降级')).toBeInTheDocument();
    expect(screen.getByText('瞬时失败')).toBeInTheDocument();
    const promptSummary = screen.getAllByText('脱敏 Prompt 片段')[0];
    const details = promptSummary.closest('details')!;
    expect(details).not.toHaveAttribute('open');
    expect(within(details).getByText('脱敏后的 Prompt 内容')).toBeInTheDocument();
  });
});
