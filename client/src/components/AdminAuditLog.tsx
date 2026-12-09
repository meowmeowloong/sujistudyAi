import { useEffect, useState } from 'react';
import type { FormEvent } from 'react';
import { listAdminAuditLogs } from '../api';
import type { AdminAuditPage } from '../api';
import { errorMessage } from '../lib/formatters';
import { GlassSelect } from './GlassSelect';

const actions: Record<string, string> = {
  SETTINGS_UPDATED: '修改系统设置',
  SYSTEM_MODEL_SAVED: '保存共享模型',
  SYSTEM_MODEL_DELETED: '删除共享模型',
  USER_CREATED: '新建用户',
  USER_UPDATED: '修改用户',
  USER_QUOTA_RESET: '清零今日用量',
  USER_PASSWORD_RESET: '重置密码',
  USER_TOKENS_REVOKED: '强制下线',
};

const targetTypes: Record<string, string> = {
  SYSTEM_SETTINGS: '系统设置',
  SYSTEM_MODEL: '共享模型',
  USER: '用户',
};

const emptyFilters = { action: '', from: '', to: '' };
const pageSize = 20;

export default function AdminAuditLog() {
  const [filters, setFilters] = useState(emptyFilters);
  const [query, setQuery] = useState({ ...emptyFilters, page: 1 });
  const [result, setResult] = useState<AdminAuditPage | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');

  useEffect(() => {
    const controller = new AbortController();
    setLoading(true);
    setError('');
    void listAdminAuditLogs({ ...query, size: pageSize }, controller.signal).then((data) => {
      if (!controller.signal.aborted) setResult(data);
    }).catch((cause: unknown) => {
      if (!controller.signal.aborted) setError(errorMessage(cause));
    }).finally(() => {
      if (!controller.signal.aborted) setLoading(false);
    });
    return () => controller.abort();
  }, [query]);

  function filterLogs(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    setQuery({ ...filters, page: 1 });
  }

  const totalPages = Math.max(1, Math.ceil((result?.total ?? 0) / pageSize));
  const page = result?.page ?? 1;

  return <>
    <form className="panel admin-search-form admin-audit-filters" onSubmit={filterLogs}>
      <label>动作类型
        <GlassSelect
          aria-label="动作类型"
          value={filters.action}
          options={[
            { value: '', label: '全部动作' },
            ...Object.entries(actions).map(([action, label]) => ({ value: action, label })),
          ]}
          onChange={(value) => setFilters({ ...filters, action: value })}
        />
      </label>
      <label>开始日期
        <input type="date" value={filters.from} max={filters.to || undefined}
          onChange={(event) => setFilters({ ...filters, from: event.target.value })} />
      </label>
      <label>结束日期
        <input type="date" value={filters.to} min={filters.from || undefined}
          onChange={(event) => setFilters({ ...filters, to: event.target.value })} />
      </label>
      <button type="submit" disabled={loading}>筛选</button>
    </form>

    <div className="panel admin-table-panel">
      {loading ? <p role="status">正在加载操作审计…</p> : error ? (
        <div className="setup-error-box">
          <p className="error" role="alert">{error}</p>
          <button type="button" onClick={() => setQuery({ ...query })}>重试加载</button>
        </div>
      ) : !result?.items.length ? <p className="muted">没有匹配的操作记录。</p> : (
        <div className="admin-table-wrap">
          <table className="admin-table" aria-label="管理员操作记录">
            <thead><tr>
              <th scope="col">操作时间</th>
              <th scope="col">管理员</th>
              <th scope="col">动作</th>
              <th scope="col">目标</th>
              <th scope="col">变更摘要</th>
              <th scope="col">客户端地址</th>
            </tr></thead>
            <tbody>{result.items.map((entry) => (
              <tr key={entry.id}>
                <td><time dateTime={entry.createdAt}>{new Date(entry.createdAt).toLocaleString('zh-CN', { hour12: false })}</time></td>
                <td>{entry.actorUsername}{entry.actorId !== null && <span className="muted"> #{entry.actorId}</span>}</td>
                <td>{actions[entry.action] ?? entry.action}</td>
                <td>{targetTypes[entry.targetType] ?? entry.targetType}{entry.targetId && ` · ${entry.targetId}`}</td>
                <td className="admin-audit-summary">{entry.summary || '—'}</td>
                <td>{entry.clientIp || '—'}</td>
              </tr>
            ))}</tbody>
          </table>
        </div>
      )}

      {result && !error && <div className="admin-pagination">
        <span className="muted">共 {result.total} 条记录 · 第 {page} ／ {totalPages} 页</span>
        <div className="account-actions">
          <button type="button" disabled={loading || page <= 1} onClick={() => setQuery({ ...query, page: page - 1 })}>
            上一页
          </button>
          <button type="button" disabled={loading || page >= totalPages} onClick={() => setQuery({ ...query, page: page + 1 })}>
            下一页
          </button>
        </div>
      </div>}
    </div>
  </>;
}
