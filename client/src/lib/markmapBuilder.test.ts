import { describe, expect, it } from 'vitest';
import { Transformer } from 'markmap-lib';
import type { PackView } from '../api';
import { buildPackMindmapMarkdown, parsePointAnchorId } from './markmapBuilder';

const pack: PackView = {
  pack: { id: 1, runId: 'run-1', title: '计算机网络', status: 'DONE', structureJson: null },
  points: [
    {
      point: {
        id: 11, packId: 1, section: '传输层', pointName: 'TCP 握手',
        conclusion: '建立可靠连接。', status: 'DONE', orderIndex: 1,
        pastExamHits: 3, examHeatScore: 12,
      },
      evidences: [],
    },
    {
      point: {
        id: 12, packId: 1, section: '应用层', pointName: 'HTTP [缓存]\n与代理',
        conclusion: '减少重复传输。', status: 'PENDING_CONFIRM', orderIndex: 2,
        examHeatScore: 30,
      },
      evidences: [],
    },
    {
      point: {
        id: 13, packId: 1, section: '', pointName: '未分类考点',
        conclusion: '补充内容。', status: 'DONE', orderIndex: 3,
      },
      evidences: [],
    },
  ],
  quickRefs: [],
  contrasts: [],
  supplements: [],
  emphases: [
    {
      id: 31, packId: 1, materialId: 5, pointId: 11, category: 'MUST_TEST',
      summary: '三次握手必考', startMs: 0, endMs: 1000, orderIndex: 1,
    },
    {
      id: 32, packId: 1, materialId: 5, pointId: 12, category: 'TRAP',
      summary: '缓存易错', startMs: 1000, endMs: 2000, orderIndex: 2,
    },
  ],
};

function decodeHtml(html: string) {
  const textarea = document.createElement('textarea');
  textarea.innerHTML = html;
  return textarea.value;
}

describe('buildPackMindmapMarkdown', () => {
  it('按章节生成层级、进度与考点徽章', () => {
    const markdown = buildPackMindmapMarkdown(pack, new Set([11]));
    expect(markdown).toContain('# 计算机网络');
    expect(markdown).toContain('## 传输层（1/1）');
    expect(markdown).toContain('## 应用层（0/1）');
    expect(markdown).toContain('## 未分章节（0/1）');
    expect(markdown).toContain(
      '### [TCP 握手 ★必考 🔥真题3份 ✓已掌握](#point-11)',
    );
    expect(markdown).toContain(
      '### [HTTP \\[缓存\\] 与代理 ⚡重点 🔥热度30 待确认](#point-12)',
    );
    expect(markdown).toContain('### [未分类考点](#point-13)');
  });

  it('交给 markmap-lib Transformer 后保持章节与叶子层级', () => {
    const markdown = buildPackMindmapMarkdown(pack, new Set([11]));
    const { root } = new Transformer().transform(markdown);

    expect(root.payload?.tag).toBe('h1');
    expect(decodeHtml(root.content)).toBe('计算机网络');
    expect(root.children).toHaveLength(3);

    const transport = root.children[0];
    expect(transport.payload?.tag).toBe('h2');
    expect(decodeHtml(transport.content)).toBe('传输层（1/1）');
    expect(transport.children).toHaveLength(1);

    const handshake = transport.children[0];
    expect(handshake.payload?.tag).toBe('h3');
    expect(handshake.content).toContain('href="#point-11"');
    const handshakeText = decodeHtml(handshake.content);
    expect(handshakeText).toContain('TCP 握手');
    expect(handshakeText).toContain('★必考');
    expect(handshakeText).toContain('🔥真题3份');
    expect(handshakeText).toContain('✓已掌握');

    const application = root.children[1];
    expect(decodeHtml(application.content)).toBe('应用层（0/1）');
    const http = application.children[0];
    expect(http.content).toContain('href="#point-12"');
    const httpText = decodeHtml(http.content);
    expect(httpText).toContain('HTTP [缓存] 与代理');
    expect(httpText).toContain('⚡重点');
    expect(httpText).toContain('🔥热度30');
    expect(httpText).toContain('待确认');
    expect(httpText).not.toContain('已掌握');

    const uncategorized = root.children[2];
    expect(decodeHtml(uncategorized.content)).toBe('未分章节（0/1）');
    expect(uncategorized.children[0].content).toContain('href="#point-13"');
  });

  it('没有考点时仍保留根标题且不生成章节', () => {
    const emptyPack: PackView = { ...pack, points: [], emphases: [] };
    const markdown = buildPackMindmapMarkdown(emptyPack, new Set());
    expect(markdown).toBe('# 计算机网络');
    const { root } = new Transformer().transform(markdown);
    expect(decodeHtml(root.content)).toBe('计算机网络');
    expect(root.children).toHaveLength(0);
  });

  it('标题为空时回退到默认标题', () => {
    const untitledPack: PackView = {
      ...pack,
      pack: { ...pack.pack, title: '' },
      points: [],
    };
    expect(buildPackMindmapMarkdown(untitledPack, new Set())).toBe('# 复习知识导图');
  });
});

describe('parsePointAnchorId', () => {
  it('只解析标准考点锚点', () => {
    expect(parsePointAnchorId('#point-12')).toBe(12);
    expect(parsePointAnchorId('#point-0')).toBe(0);
    expect(parsePointAnchorId('#point-abc')).toBeNull();
    expect(parsePointAnchorId('#point-12-extra')).toBeNull();
    expect(parsePointAnchorId('#other-12')).toBeNull();
    expect(parsePointAnchorId('#point-')).toBeNull();
    expect(parsePointAnchorId(null)).toBeNull();
    expect(parsePointAnchorId(undefined)).toBeNull();
  });
});
