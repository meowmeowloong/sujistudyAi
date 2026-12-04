import { ExternalLink, Globe, Sparkles } from 'lucide-react';
import type { PackPoint, PointSupplement, SupplementMode } from '../api';
import { webSourceHref } from '../lib/formatters';
import type { requestFailure } from '../lib/formatters';
import RichText from './RichText';
import { RequestNotice } from './Ui';

export type SupplementActivity = {
  pendingMode: SupplementMode | null;
  failure: ReturnType<typeof requestFailure> | null;
  added: PointSupplement[];
};

export default function PointSupplements({ point, saved, activity, onGenerate, onOpenSettings }: {
  point: PackPoint;
  saved?: PointSupplement[];
  activity?: SupplementActivity;
  onGenerate: (mode: SupplementMode) => void;
  onOpenSettings: () => void;
}) {
  const canSupplement = point.status === 'PENDING_CONFIRM';
  if (!canSupplement && !saved?.length && !activity?.added.length) return null;

  const supplements = new Map<number, PointSupplement>();
  for (const record of saved ?? []) supplements.set(record.id, record);
  for (const record of activity?.added ?? []) supplements.set(record.id, record);
  const pendingMode = activity?.pendingMode;

  return <div className="point-supplements">
    {canSupplement && <>
      <div className="supplement-actions" role="group" aria-label={`${point.pointName}的 AI 补充`}>
        <button type="button" disabled={!!pendingMode} onClick={() => onGenerate('MODEL_KNOWLEDGE')}>
          <Sparkles aria-hidden="true" size={16} />AI 用已学知识补充
        </button>
        <button type="button" disabled={!!pendingMode} onClick={() => onGenerate('WEB_SEARCH')}>
          <Globe aria-hidden="true" size={16} />AI 联网检索后补充
        </button>
        <span className="muted" role="status">
          {pendingMode && (pendingMode === 'WEB_SEARCH' ? '正在联网补充考点…' : '正在补充考点…')}
        </span>
      </div>
      {activity?.failure && <RequestNotice failure={activity.failure} onOpenSettings={onOpenSettings} />}
    </>}
    {[...supplements.values()].map((record) => <div className="supplement-record" key={record.id}>
      <h5>{record.mode === 'WEB_SEARCH' ? 'AI 补充（联网检索）' : 'AI 补充（未联网）'}</h5>
      <RichText text={record.content} />
      {record.sources.length > 0 && <ol className="supplement-sources" aria-label="网页来源">
        {record.sources.map((source) => {
          const href = webSourceHref(source.url);
          const title = source.title || source.url;
          return <li key={source.index} value={source.index}>
            {href ? <a href={href} target="_blank" rel="noopener noreferrer">
              {title} <ExternalLink aria-hidden="true" size={13} />
            </a> : title}
            {source.cited && <span className="badge">已引用</span>}
          </li>;
        })}
      </ol>}
    </div>)}
  </div>;
}
