import { describe, expect, it, vi } from 'vitest';
import type { FlashcardProgressItem, PackView } from '../api';
import { buildAnkiCsv, buildPackFlashcards, downloadAnkiCsv, escapeCsvCell, isFlashcardDue } from './flashcards';
import type { Flashcard } from './flashcards';

const pack: PackView = {
  pack: { id: 1, runId: 'run-1', title: '计算机网络', status: 'DONE', structureJson: null },
  points: [
    {
      point: {
        id: 11, packId: 1, section: '传输层', pointName: 'TCP 握手', conclusion: '建立可靠连接。',
        status: 'DONE', orderIndex: 1, pastExamHits: 2,
      },
      evidences: [
        {
          id: 1, pointId: 11, evType: 'SLIDE', locatorJson: '{"materialId":3,"page":2}',
          snippet: '   ', status: 'DONE', reason: null,
        },
        {
          id: 2, pointId: 11, evType: 'VIDEO_ASR', locatorJson: '{}',
          snippet: '三次握手用于同步序列号', status: 'DONE', reason: null,
        },
        {
          id: 3, pointId: 11, evType: 'SLIDE', locatorJson: '{}',
          snippet: '第二条证据不应进入卡片', status: 'DONE', reason: null,
        },
      ],
    },
    {
      point: {
        id: 12, packId: 1, section: '应用层', pointName: 'HTTP 缓存', conclusion: '减少重复传输。',
        status: 'DONE', orderIndex: 2,
      },
      evidences: [],
    },
  ],
  quickRefs: [],
  contrasts: [
    {
      id: 5, title: null, leftName: 'TCP', leftDesc: '面向连接', rightName: 'UDP', rightDesc: null,
      leftEvidence: [], rightEvidence: [],
    },
  ],
  supplements: [],
  emphases: [
    {
      id: 31, packId: 1, materialId: 5, pointId: 11, category: 'MUST_TEST',
      summary: '必考', startMs: 0, endMs: 1000, orderIndex: 1,
    },
  ],
};

function progressItem(nextReviewAt: string): FlashcardProgressItem {
  return {
    cardKey: 'point-11', intervalTag: 'TODAY', nextReviewAt, updatedAt: '2026-12-01T00:00:00Z',
  };
}

const sampleCards: Flashcard[] = [
  {
    cardKey: 'point-11', section: '传输层', front: 'TCP 握手\n\n（请回忆该考点的核心结论、条件与常见考法）',
    back: '建立可靠连接。', tags: ['传输层', '必考'], kind: 'point',
  },
  {
    cardKey: 'contrast-5', section: '易错辨析', front: '易错辨析：TCP vs UDP',
    back: '【TCP】面向连接\n\n【UDP】无连接', tags: ['易错辨析', '真题高频'], kind: 'contrast',
  },
];

describe('闪卡构建与导出', () => {
  it('为考点与易错辨析生成卡片并携带标签与首条非空证据', () => {
    const cards = buildPackFlashcards(pack);

    expect(cards.map((card) => card.cardKey)).toEqual(['point-11', 'point-12', 'contrast-5']);
    expect(cards[0]).toMatchObject({
      cardKey: 'point-11',
      section: '传输层',
      front: 'TCP 握手\n\n（请回忆该考点的核心结论、条件与常见考法）',
      back: '建立可靠连接。\n\n三次握手用于同步序列号',
      tags: ['传输层', '必考', '真题高频'],
      kind: 'point',
    });
    expect(cards[0].back).not.toContain('第二条证据不应进入卡片');
    expect(cards[1]).toMatchObject({
      cardKey: 'point-12',
      front: 'HTTP 缓存\n\n（请回忆该考点的核心结论、条件与常见考法）',
      back: '减少重复传输。',
      tags: ['应用层'],
      kind: 'point',
    });
    expect(cards[2]).toEqual({
      cardKey: 'contrast-5',
      section: '易错辨析',
      front: '易错辨析：TCP vs UDP',
      back: '【TCP】面向连接\n\n【UDP】',
      tags: ['易错辨析'],
      kind: 'contrast',
    });
  });

  it('判断闪卡是否到期，缺少进度或时间无效时视为待复习', () => {
    const now = Date.parse('2026-12-01T12:00:00Z');
    expect(isFlashcardDue(undefined, now)).toBe(true);
    expect(isFlashcardDue(progressItem('2026-12-01T11:59:59Z'), now)).toBe(true);
    expect(isFlashcardDue(progressItem('2026-12-01T12:00:00Z'), now)).toBe(true);
    expect(isFlashcardDue(progressItem('2026-12-01T12:00:01Z'), now)).toBe(false);
    expect(isFlashcardDue(progressItem('不是日期'), now)).toBe(true);
  });

  it('按 RFC 4180 转义逗号、引号与换行单元格', () => {
    expect(escapeCsvCell('普通文本')).toBe('普通文本');
    expect(escapeCsvCell('甲,乙')).toBe('"甲,乙"');
    expect(escapeCsvCell('他说"好"')).toBe('"他说""好"""');
    expect(escapeCsvCell('第一行\n第二行')).toBe('"第一行\n第二行"');
    expect(escapeCsvCell('第一行\r第二行')).toBe('"第一行\r第二行"');
  });

  it('生成带 UTF-8 BOM 和表头的 Anki CSV 并清理标签空格', () => {
    const cards: Flashcard[] = [
      {
        cardKey: 'card-1', section: '章节', front: '正面,含逗号', back: '背面"含引号"',
        tags: [' 标签一 ', '标签二', '标签一', ''], kind: 'point',
      },
      {
        cardKey: 'card-2', section: '章节', front: '第一行\n第二行', back: '普通背面',
        tags: ['真题'], kind: 'point',
      },
    ];

    const csv = buildAnkiCsv(cards, '计算机网络');
    expect(csv.startsWith('\uFEFF正面,背面,标签\r\n')).toBe(true);
    expect(csv).toBe(
      '\uFEFF正面,背面,标签\r\n'
      + '"正面,含逗号","背面""含引号""",标签一 标签二\r\n'
      + '"第一行\n第二行",普通背面,真题',
    );
    expect(buildAnkiCsv([])).toBe('\uFEFF正面,背面,标签');
  });

  it('导出 Anki CSV 时触发 Blob 下载并回收对象地址', () => {
    const originalCreate = URL.createObjectURL;
    const originalRevoke = URL.revokeObjectURL;
    const createdBlobs: Blob[] = [];
    let clickedDownload = '';
    let clickedHref = '';
    Object.defineProperty(URL, 'createObjectURL', {
      configurable: true,
      writable: true,
      value: vi.fn((blob: Blob) => {
        createdBlobs.push(blob);
        return 'blob:anki-1';
      }),
    });
    Object.defineProperty(URL, 'revokeObjectURL', { configurable: true, writable: true, value: vi.fn() });
    const clickSpy = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      clickedDownload = this.download;
      clickedHref = this.href;
    });

    try {
      downloadAnkiCsv(sampleCards, '计算机网络:第1章/测试');
      expect(URL.createObjectURL).toHaveBeenCalledTimes(1);
      expect(createdBlobs[0]).toBeInstanceOf(Blob);
      expect(createdBlobs[0].type).toContain('text/csv');
      expect(clickedDownload).toBe('计算机网络_第1章_测试.csv');
      expect(clickedHref).toContain('blob:anki-1');
      expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:anki-1');
      expect(document.querySelectorAll('a[download]')).toHaveLength(0);

      downloadAnkiCsv(sampleCards, null);
      expect(clickedDownload).toBe('sujistudy-flashcards.csv');
      expect(URL.revokeObjectURL).toHaveBeenLastCalledWith('blob:anki-1');
    } finally {
      clickSpy.mockRestore();
      if (originalCreate) {
        Object.defineProperty(URL, 'createObjectURL', { configurable: true, writable: true, value: originalCreate });
      } else {
        delete (URL as unknown as Record<string, unknown>).createObjectURL;
      }
      if (originalRevoke) {
        Object.defineProperty(URL, 'revokeObjectURL', { configurable: true, writable: true, value: originalRevoke });
      } else {
        delete (URL as unknown as Record<string, unknown>).revokeObjectURL;
      }
    }
  });
});
