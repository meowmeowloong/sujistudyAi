import { describe, expect, it } from 'vitest';
import { formatOptions, formatTime, groupBy, locatorNumber, readableLocator, webSourceHref } from './formatters';

describe('formatOptions', () => {
  it('formats options returned by question extraction and preserves explicit labels', () => {
    expect(formatOptions('[{"label":"A","content":"$x^2$"},{"label":"C","content":"平方"}]')).toEqual({
      options: [{ label: 'A', text: '$x^2$' }, { label: 'C', text: '平方' }],
      fallback: null,
    });
    expect(formatOptions('{"A":"大小","b":"排序","D":null}').options).toEqual([
      { label: 'A', text: '大小' }, { label: 'B', text: '排序' },
    ]);
  });

  it('keeps array positions and recognizes labels in mock options', () => {
    expect(formatOptions(['A. 优先', null, 'c、其次', 'F 传统题目', 'TCP 报文']).options).toEqual([
      { label: 'A', text: '优先' }, { label: 'C', text: '其次' },
      { label: 'F', text: '传统题目' }, { label: 'E', text: 'TCP 报文' },
    ]);
  });

  it('falls back to plain text for old, malformed or unrecognized options', () => {
    for (const raw of ['A、正确\nB、错误', '<em>遗留选项</em>', '[{"unknown":true}]']) {
      expect(formatOptions(raw)).toEqual({ options: [], fallback: raw });
    }
    expect(formatOptions(null)).toEqual({ options: [], fallback: null });
  });
});

it('groups in insertion order and formats older evidence locators', () => {
  expect(groupBy([3, 2, 1, 4], (item) => item % 2)).toEqual([[1, [3, 1]], [0, [2, 4]]]);
  expect(locatorNumber('0')).toBe(0);
  expect(locatorNumber('  ')).toBeUndefined();
  expect(locatorNumber(-1)).toBeUndefined();
  expect(formatTime(3_745_000)).toBe('62:25');
  expect(readableLocator({ evType: 'SLIDE', locatorJson: '{"slide":"3"}' })).toBe('第 3 页');
  expect(readableLocator({ evType: 'VIDEO_ASR', locatorJson: '{"startMs":0,"endMs":62000}' })).toBe('00:00–01:02');
  expect(webSourceHref('https://example.org/')).toBe('https://example.org/');
  expect(webSourceHref('javascript:void(0)')).toBeUndefined();
});

