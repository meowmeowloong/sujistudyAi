import { useId } from 'react';
import { Check, Circle, CircleAlert, ListChecks, LoaderCircle } from 'lucide-react';
import type { HarnessStep, RunView } from '../api';

const phaseLabels: Record<string, string> = {
  PLANNER: '整理大纲',
  HARVESTER: '提取材料',
  ALIGNER: '对齐证据',
  WRITER: '撰写笔记',
  CRITIC: '校验结论',
  EXAMINER: '生成辨析',
};
const phaseRoles = Object.keys(phaseLabels);
const nextRole: Record<string, string> = { PLANNER: 'HARVESTER', HARVESTER: 'ALIGNER', ALIGNER: 'WRITER', WRITER: 'CRITIC' };
const runLabels: Record<string, string> = { PENDING: '排队中', RUNNING: '生成中', DONE: '生成完成', FAILED: '生成失败' };
const stepStatuses = {
  SUCCESS: { label: '已完成', className: 'success', icon: Check },
  RUNNING: { label: '进行中', className: 'running', icon: LoaderCircle },
  FAILED: { label: '失败', className: 'failed', icon: CircleAlert },
  PENDING: { label: '待执行', className: 'pending', icon: Circle },
  SKIPPED: { label: '未执行', className: 'pending', icon: Circle },
  WAITING: { label: '等待更新', className: 'pending', icon: Circle },
  UNREPORTED: { label: '未记录', className: 'pending', icon: Circle },
};

type DisplayStep = Pick<HarnessStep, 'role' | 'status' | 'errorMessage' | 'attempt' | 'tokenUsage'
  | 'modelName' | 'fallbackUsed' | 'promptSnippet' | 'errorType'> & { key: string; durationMs?: number };

export default function RunProgress({ run, busy }: { run: RunView | null; busy: boolean }) {
  const id = useId();
  if (!run && !busy) return null;

  const status = run?.run.status;
  const observed = [...(run?.steps ?? [])].sort((first, second) => first.stepIndex - second.stepIndex);
  const last = observed.at(-1);
  const activeRole = status === 'RUNNING' && (!last || last.status === 'SUCCESS')
    ? last ? nextRole[last.role] : phaseRoles[0] : undefined;
  const failedRole = status === 'FAILED' && !observed.some((step) => step.status === 'FAILED')
    ? run?.run.failedRole : null;
  const represented = new Set(observed.map(({ role }) => role));
  const rows: DisplayStep[] = observed.map((step, index) => ({
    ...step,
    key: `step-${step.stepIndex}-${step.id ?? index}`,
  }));
  if (activeRole) {
    rows.push({ role: activeRole, status: 'RUNNING', key: 'active' });
    represented.add(activeRole);
  }
  if (failedRole) {
    rows.push({ role: failedRole, status: 'FAILED', key: 'failed-role' });
    represented.add(failedRole);
  }
  const remainingStatus = status === 'FAILED' ? 'SKIPPED' : status === 'DONE' ? 'UNREPORTED'
    : status === 'RUNNING' && !activeRole ? 'WAITING' : 'PENDING';
  for (const role of phaseRoles) {
    if (!represented.has(role)) rows.push({ role, status: remainingStatus, key: `remaining-${role}` });
  }
  const progressByRole = new Map(rows.map(({ role, status }) => [role, status]));
  const completed = phaseRoles.filter((role) => progressByRole.get(role) === 'SUCCESS').length;

  return <section className="pipeline" aria-labelledby={id}>
    <div className="pipeline-heading">
      <h3 id={id}><ListChecks aria-hidden="true" />生成步骤</h3>
      {typeof run?.totalTokenUsage === 'number' && <span className="pipeline-trace-total">
        累计 Token {run.totalTokenUsage}
        {typeof run.tokenSoftBudget === 'number' && ` / 软预算 ${run.tokenSoftBudget}`}
        {run.tokenSoftBudgetExceeded && <em className="pipeline-chip budget">超出软预算</em>}
      </span>}
      <span className="pipeline-status" role="status">{status ? runLabels[status] ?? status : '正在获取生成状态…'}</span>
    </div>
    <progress aria-label="生成进度" aria-valuetext={`${completed} ／ ${phaseRoles.length} 个阶段完成`}
      className="pipeline-meter" max={phaseRoles.length} value={completed} />
    <ol className="pipeline-steps" role="list">
      {rows.map((step) => {
        const { label, className, icon: Icon } = stepStatuses[step.status as keyof typeof stepStatuses] ?? stepStatuses.UNREPORTED;
        return <li className={`pipeline-step ${className}`} key={step.key}
          aria-current={step.status === 'RUNNING' ? 'step' : undefined}>
          <span className="pipeline-step-icon"><Icon aria-hidden="true" /></span>
          <div className="pipeline-step-content">
            <strong>{phaseLabels[step.role] ?? step.role}</strong>
            <span className="muted">{label}</span>
            {typeof step.attempt === 'number' && step.attempt > 0 &&
              <span className="pipeline-chip">第 {step.attempt} 次尝试</span>}
            {typeof step.tokenUsage === 'number' &&
              <span className="pipeline-chip">Token {step.tokenUsage}</span>}
            {step.modelName && <span className="pipeline-chip model">{step.modelName}</span>}
            {step.fallbackUsed && <span className="pipeline-chip fallback">已降级</span>}
            {step.errorType === 'TRANSIENT' &&
              <span className="pipeline-chip error-type">瞬时失败</span>}
            {step.errorType === 'DETERMINISTIC' &&
              <span className="pipeline-chip error-type">确定性失败</span>}
            {step.errorMessage && <p className="error">{step.errorMessage}</p>}
            {step.promptSnippet && <details className="pipeline-prompt">
              <summary>脱敏 Prompt 片段</summary>
              <pre>{step.promptSnippet}</pre>
            </details>}
          </div>
          {typeof step.durationMs === 'number' &&
            <span className="pipeline-duration muted">{(step.durationMs / 1000).toFixed(2)} 秒</span>}
        </li>;
      })}
    </ol>
  </section>;
}
