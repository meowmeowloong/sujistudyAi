import { describe, expect, it } from 'vitest';
import type { PackPoint } from '../api';
import {
  estimatePointWordCount,
  estimateReadingMinutes,
  estimateTextWordCount,
  formatReadingTime,
  summarizePointsProgress,
} from './readingProgress';

function makePoint(id: number, pointName: string, conclusion: string): PackPoint {
  return {
    id,
    packId: 1,
    section: '传输层',
    pointName,
    conclusion,
    status: 'DONE',
    orderIndex: id,
  };
}

describe('阅读进度估算', () => {
  it('按中文逐字与英文连续字母数字分别统计词数', () => {
    expect(estimateTextWordCount('三次握手必考')).toBe(6);
    expect(estimateTextWordCount('TCP uses a handshake.')).toBe(4);
    expect(estimateTextWordCount("TCP's handshake")).toBe(2);
    expect(estimateTextWordCount('使用 TCP 建立可靠连接')).toBe(9);
    expect(estimateTextWordCount('HTTP 2 协议')).toBe(4);
    expect(estimateTextWordCount('')).toBe(0);
    expect(estimateTextWordCount('，。！')).toBe(0);
    expect(estimateTextWordCount(null)).toBe(0);
    expect(estimateTextWordCount(undefined)).toBe(0);
  });

  it('合并考点名称与结论估算单个考点词数', () => {
    expect(estimatePointWordCount({ pointName: 'TCP 握手', conclusion: '建立可靠连接。' })).toBe(9);
    expect(estimatePointWordCount({ pointName: '', conclusion: '' })).toBe(0);
  });

  it('按每分钟 350 词向上取整估算阅读分钟数', () => {
    expect(estimateReadingMinutes(0)).toBe(0);
    expect(estimateReadingMinutes(-10)).toBe(0);
    expect(estimateReadingMinutes(1)).toBe(1);
    expect(estimateReadingMinutes(350)).toBe(1);
    expect(estimateReadingMinutes(351)).toBe(2);
    expect(estimateReadingMinutes(700, 300)).toBe(3);
  });

  it('格式化阅读时间', () => {
    expect(formatReadingTime(0)).toBe('0 分钟');
    expect(formatReadingTime(-2)).toBe('0 分钟');
    expect(formatReadingTime(3)).toBe('约 3 分钟');
  });

  it('汇总考点总数、掌握比例、全篇与剩余阅读时间', () => {
    const points = [
      makePoint(11, 'TCP 握手', '建立可靠连接。'),
      makePoint(12, 'HTTP 缓存', '减少重复传输。'),
      makePoint(13, '拥塞控制', '控制发送速率'),
    ];
    expect(summarizePointsProgress(points, new Set())).toEqual({
      total: 3,
      mastered: 0,
      percent: 0,
      wordCount: 28,
      totalMinutes: 1,
      remainingMinutes: 1,
    });
    expect(summarizePointsProgress(points, new Set([11, 13]))).toEqual({
      total: 3,
      mastered: 2,
      percent: 67,
      wordCount: 28,
      totalMinutes: 1,
      remainingMinutes: 1,
    });
    expect(summarizePointsProgress(points, new Set([11, 12, 13]))).toEqual({
      total: 3,
      mastered: 3,
      percent: 100,
      wordCount: 28,
      totalMinutes: 1,
      remainingMinutes: 0,
    });
    expect(summarizePointsProgress([], new Set([11]))).toEqual({
      total: 0,
      mastered: 0,
      percent: 0,
      wordCount: 0,
      totalMinutes: 0,
      remainingMinutes: 0,
    });
  });

  it('长篇内容按总词数与未掌握词数分别换算阅读时间', () => {
    const longText = 'a '.repeat(400);
    const points = [
      makePoint(21, '长考点一', longText),
      makePoint(22, '长考点二', longText),
    ];
    const summary = summarizePointsProgress(points, new Set([21]));
    expect(summary.mastered).toBe(1);
    expect(summary.percent).toBe(50);
    expect(summary.totalMinutes).toBe(estimateReadingMinutes(summary.wordCount));
    expect(summary.totalMinutes).toBe(3);
    expect(summary.remainingMinutes).toBe(2);
  });
});
