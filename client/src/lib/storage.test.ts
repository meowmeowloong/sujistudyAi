import { beforeEach, describe, expect, it, vi } from 'vitest';
import { readRecentRuns, readRunId, rememberRun, removeRecentRun, writeRunId } from './storage';

beforeEach(() => {
  localStorage.clear();
  window.history.replaceState(null, '', '/');
});

describe('recent review notes', () => {
  it('keeps up to 20 unique records per account and promotes reopened records', () => {
    for (let index = 0; index < 22; index += 1) rememberRun(17, String(index), '笔记', index);
    expect(readRecentRuns(17).map(({ runId }) => runId)).toEqual(
      Array.from({ length: 20 }, (_, index) => String(21 - index)),
    );
    rememberRun(17, '4', '最新标题', 30);
    expect(readRecentRuns(17)[0]).toEqual({ runId: '4', title: '最新标题', updatedAt: 30 });
    expect(readRecentRuns(17)).toHaveLength(20);
    expect(readRecentRuns(18)).toEqual([]);
    expect(removeRecentRun(17, '4')).toHaveLength(19);
    expect(readRecentRuns(17).some(({ runId }) => runId === '4')).toBe(false);
  });

  it('handles broken and unavailable storage without blocking opening a note', () => {
    localStorage.setItem('sujistudy.recent-runs.17', '{');
    expect(readRecentRuns(17)).toEqual([]);
    const read = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => { throw new Error('blocked'); });
    const write = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw new Error('blocked'); });
    try {
      expect(rememberRun(17, 'run-id', '笔记', 5)).toEqual([{ runId: 'run-id', title: '笔记', updatedAt: 5 }]);
    } finally {
      read.mockRestore();
      write.mockRestore();
    }
  });
});

it('round-trips the run ID while preserving other query parameters and the fragment', () => {
  window.history.replaceState({ previous: true }, '', '/?keep=1#chapter');
  writeRunId('run & 中文');
  expect(readRunId()).toBe('run & 中文');
  expect(location.search).toBe('?keep=1&runId=run+%26+%E4%B8%AD%E6%96%87');
  expect(location.hash).toBe('#chapter');
  writeRunId(null, 'replace');
  expect(location.search).toBe('?keep=1');
  expect(window.history.state).toEqual({ previous: true });
});
