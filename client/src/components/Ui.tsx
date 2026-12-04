import { AlertCircle, BookOpen, Check, Circle, Clock3, LoaderCircle, Settings2 } from 'lucide-react';
import type { requestFailure } from '../lib/formatters';

const statuses = {
  DONE: ['确定', 'done', Check],
  SUCCESS: ['完成', 'done', Check],
  READY: ['可用', 'done', Check],
  PENDING_CONFIRM: ['待确认', 'pending', Clock3],
  PENDING: ['排队中', 'pending', Clock3],
  RUNNING: ['进行中', 'active', LoaderCircle],
  PROCESSING: ['处理中', 'active', LoaderCircle],
  FAILED: ['失败', 'failed', AlertCircle],
} as const;

export function Brand() {
  return <div className="brand">
    <span className="brand-mark"><BookOpen size={20} aria-hidden="true" /></span>
    <span>速吉学习</span>
  </div>;
}

export function Badge({ status }: { status: string }) {
  const [label, tone, Icon] = Object.hasOwn(statuses, status)
    ? statuses[status as keyof typeof statuses] : [status, 'neutral', Circle];
  return <span className={`badge badge-${tone}`}><Icon size={13} aria-hidden="true" />{label}</span>;
}

export function RequestNotice({ failure, onOpenSettings }: {
  failure: ReturnType<typeof requestFailure>;
  onOpenSettings: () => void;
}) {
  if (!failure.quotaExhausted) return <p className="error" role="alert">{failure.message}</p>;
  return <div className="quota-notice">
    <p role="alert">{failure.message}</p>
    <button type="button" onClick={onOpenSettings}><Settings2 size={16} aria-hidden="true" />打开设置</button>
  </div>;
}

export function Skeleton({ label }: { label: string }) {
  return <div className="skeleton" role="status">
    <span className="visually-hidden">{label}</span>
    <div className="skeleton-card" aria-hidden="true">
      <span /><span /><span /><span />
    </div>
    <div className="skeleton-card" aria-hidden="true">
      <span /><span /><span />
    </div>
  </div>;
}
