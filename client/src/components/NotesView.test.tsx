// @vitest-environment jsdom
import '@testing-library/jest-dom/vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError, getFlashcardProgress, listMaterials, listQuestions, refreshPackExamFrequency, setPointMastery, supplementPoint } from '../api';
import type { Material, PackEvidence, PackPointQuestion, PackView, Question } from '../api';
import NotesView from './NotesView';

const { toastMock } = vi.hoisted(() => ({ toastMock: vi.fn() }));

vi.mock('../api', async (importOriginal) => ({
  ...await importOriginal<typeof import('../api')>(),
  supplementPoint: vi.fn(),
  listQuestions: vi.fn(),
  listMaterials: vi.fn(),
  refreshPackExamFrequency: vi.fn(),
  setPointMastery: vi.fn(),
  getFlashcardProgress: vi.fn(),
}));

vi.mock('./Toast', () => ({ useToast: () => toastMock }));
vi.mock('./MindmapView', () => ({
  default: ({ onSelectPoint }: { onSelectPoint: (pointId: number) => void }) => (
    <div>
      <p>模拟知识导图</p>
      <button type="button" onClick={() => onSelectPoint(12)}>跳转到 HTTP 缓存</button>
    </div>
  ),
}));

const evidence: PackEvidence = {
  id: 7, pointId: 11, evType: 'SLIDE', locatorJson: '{"materialId":3,"page":2}',
  snippet: '三次握手的用途', status: 'DONE', reason: null,
};

const pack: PackView = {
  pack: { id: 1, runId: 'run-1', title: '计算机网络', status: 'DONE', structureJson: null },
  points: [
    {
      point: {
        id: 11, packId: 1, section: '传输层', pointName: 'TCP 握手',
        conclusion: '建立**可靠连接**。', status: 'DONE', orderIndex: 1,
      },
      evidences: [evidence],
    },
    {
      point: {
        id: 12, packId: 1, section: '应用层', pointName: 'HTTP 缓存',
        conclusion: '减少重复传输。', status: 'PENDING_CONFIRM', orderIndex: 2,
      },
      evidences: [],
    },
  ],
  quickRefs: [],
  contrasts: [],
  supplements: [],
};

const packWithEmphasis: PackView = {
  ...pack,
  emphases: [
    {
      id: 31, packId: 1, materialId: 5, pointId: 11, category: 'MUST_TEST',
      summary: '三次握手必考', startMs: 5000, endMs: 9000, orderIndex: 1,
    },
    {
      id: 32, packId: 1, materialId: 5, pointId: null, category: 'HOMEWORK',
      summary: '课后作业做第三章', startMs: 12000, endMs: 15000, orderIndex: 2,
    },
  ],
};

const examPointQuestion: PackPointQuestion = {
  id: 101, packId: 1, pointId: 11, materialId: 8, questionId: 801,
  sourceType: 'PAST_EXAM', yearTag: '2024', isRepeatStem: true,
  matchReason: '与 2024 真题第 1 题考点一致',
};

const quizPointQuestion: PackPointQuestion = {
  id: 102, packId: 1, pointId: 12, materialId: 9, questionId: 901,
  sourceType: 'QUIZ', yearTag: '2023', isRepeatStem: false, matchReason: null,
};

const packWithFrequency: PackView = {
  ...pack,
  points: [
    {
      point: {
        id: 11, packId: 1, section: '传输层', pointName: 'TCP 握手',
        conclusion: '建立**可靠连接**。', status: 'DONE', orderIndex: 2,
        examPaperHits: 2, pastExamHits: 3, totalQuestionHits: 5,
        examHeatScore: 12, examYearsJson: '["2024","2023"]',
      },
      evidences: [evidence],
    },
    {
      point: {
        id: 12, packId: 1, section: '应用层', pointName: 'HTTP 缓存',
        conclusion: '减少重复传输。', status: 'PENDING_CONFIRM', orderIndex: 1,
        examPaperHits: 0, pastExamHits: 1, totalQuestionHits: 2,
        examHeatScore: 30, examYearsJson: '["2022"]',
      },
      evidences: [],
    },
    {
      point: {
        id: 13, packId: 1, section: '传输层', pointName: 'TCP 拥塞控制',
        conclusion: '控制发送速率。', status: 'DONE', orderIndex: 1,
        examHeatScore: 12,
      },
      evidences: [],
    },
  ],
  pointQuestions: [examPointQuestion, quizPointQuestion],
};

const examMaterialQuestions: Question[] = [
  { id: 801, questionNo: '3', stem: '简述 TCP 三次握手过程。', optionsJson: null, answer: null, section: null },
  { id: 802, questionNo: '4', stem: '说明拥塞窗口的作用。', optionsJson: null, answer: null, section: null },
];

const quizMaterialQuestions: Question[] = [
  { id: 901, questionNo: '2', stem: 'HTTP 缓存命中后返回什么状态码？', optionsJson: null, answer: null, section: null },
];

const readyMaterials: Material[] = [
  { id: 21, title: '2024 年期末考试真题', materialType: 'PAST_EXAM', status: 'READY' },
  { id: 22, title: '第三章章节习题', materialType: 'QUIZ', status: 'READY' },
  { id: 23, title: '配套作业', materialType: 'ASSIGNMENT', status: 'READY' },
  { id: 24, title: '课堂录像', materialType: 'VIDEO', status: 'READY' },
  { id: 25, title: '处理中的模拟卷', materialType: 'PAST_EXAM', status: 'PROCESSING' },
];

function noteProps() {
  return {
    pack, active: true, preview: null, citation: null,
    onPreview: vi.fn(), onAsk: vi.fn(), onOpenSettings: vi.fn(), onQuotaChanged: vi.fn(), onPackUpdated: vi.fn(),
  };
}

afterEach(() => {
  cleanup();
  vi.resetAllMocks();
});

describe('NotesView', () => {
  it('按状态与正文关键词筛选，同时更新章节目录', () => {
    render(<NotesView {...noteProps()} />);

    expect(screen.getByText('可靠连接').tagName).toBe('STRONG');
    fireEvent.click(screen.getByRole('button', { name: '传输层' }));
    expect(screen.getByRole('heading', { name: '传输层' })).toHaveFocus();

    fireEvent.click(screen.getByRole('button', { name: '待确认' }));
    expect(screen.queryByRole('article', { name: 'TCP 握手' })).toBeNull();
    expect(screen.queryByRole('button', { name: '传输层' })).toBeNull();
    expect(screen.getByRole('article', { name: 'HTTP 缓存' })).toBeVisible();

    fireEvent.change(screen.getByRole('searchbox'), { target: { value: '可靠连接' } });
    expect(screen.getByText('没有符合条件的考点。')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '全部' }));
    expect(screen.getByRole('article', { name: 'TCP 握手' })).toBeVisible();
    expect(screen.queryByRole('article', { name: 'HTTP 缓存' })).toBeNull();
  });

  it('接受助手引用并定位到被筛掉的考点，切换工作区后保留选中的标签', () => {
    const props = noteProps();
    const { rerender } = render(<NotesView {...props} />);
    fireEvent.click(screen.getByRole('button', { name: '确定' }));
    fireEvent.change(screen.getByRole('searchbox'), { target: { value: '握手' } });
    fireEvent.click(screen.getByRole('button', { name: '速查表' }));

    const citation = { pointId: 12 };
    rerender(<NotesView {...props} citation={citation} />);
    expect(screen.getByRole('button', { name: '笔记' })).toHaveAttribute('aria-pressed', 'true');
    expect(screen.getByRole('article', { name: 'HTTP 缓存' })).toHaveFocus();
    expect(screen.getByRole('searchbox')).toHaveValue('');
    expect(screen.getByRole('button', { name: '全部' })).toHaveAttribute('aria-pressed', 'true');

    fireEvent.click(screen.getByRole('button', { name: '证据' }));
    rerender(<NotesView {...props} citation={citation} active={false} />);
    rerender(<NotesView {...props} citation={citation} />);
    expect(screen.getByRole('button', { name: '证据' })).toHaveAttribute('aria-pressed', 'true');
  });

  it('切换到知识导图渲染导图，点击节点回到笔记并清除筛选定位考点', async () => {
    render(<NotesView {...noteProps()} />);
    fireEvent.click(screen.getByRole('button', { name: '待确认' }));
    fireEvent.change(screen.getByRole('searchbox'), { target: { value: 'HTTP' } });
    fireEvent.click(screen.getByRole('button', { name: '真题高频' }));
    expect(screen.getByText('没有符合条件的考点。')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: '知识导图' }));
    expect(screen.getByRole('button', { name: '知识导图' })).toHaveAttribute('aria-pressed', 'true');
    expect(await screen.findByText('模拟知识导图')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: '跳转到 HTTP 缓存' }));
    expect(screen.getByRole('button', { name: '笔记' })).toHaveAttribute('aria-pressed', 'true');
    expect(screen.getByRole('button', { name: '全部' })).toHaveAttribute('aria-pressed', 'true');
    expect(screen.getByRole('searchbox')).toHaveValue('');
    expect(screen.getByRole('button', { name: '真题高频' })).toHaveAttribute('aria-pressed', 'false');
    expect(screen.getByRole('article', { name: 'HTTP 缓存' })).toHaveFocus();
  });

  it('把具体考点传给助手，并保留原来的出处跳转', () => {
    const props = noteProps();
    const { rerender } = render(<NotesView {...props} />);

    fireEvent.click(screen.getByRole('button', { name: '问 AI：TCP 握手' }));
    expect(props.onAsk).toHaveBeenCalledWith(expect.stringContaining('TCP 握手'));

    const source = screen.getByRole('button', { name: /课件/ });
    fireEvent.click(source);
    expect(props.onPreview).toHaveBeenCalledWith(evidence, 'TCP 握手');
    rerender(<NotesView {...props} preview={evidence} />);
    expect(source).toHaveAttribute('aria-pressed', 'true');
  });

  it('补充考点遭遇额度限制时保留设置入口', async () => {
    vi.mocked(supplementPoint).mockRejectedValue(new ApiError('今日额度已用完。', 429, 'QUOTA_EXHAUSTED'));
    const props = noteProps();
    render(<NotesView {...props} />);

    fireEvent.click(screen.getByRole('button', { name: 'AI 用已学知识补充' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('今日额度已用完。');
    fireEvent.click(screen.getByRole('button', { name: '打开设置' }));
    expect(supplementPoint).toHaveBeenCalledWith('run-1', 12, 'MODEL_KNOWLEDGE', expect.any(AbortSignal));
    expect(props.onOpenSettings).toHaveBeenCalledOnce();
    expect(props.onQuotaChanged).toHaveBeenCalledOnce();
  });

  it('展示可折叠的老师课堂叮嘱面板，点击条目与考点徽章均定位视频出处', () => {
    const props = { ...noteProps(), pack: packWithEmphasis };
    render(<NotesView {...props} />);

    const toggle = screen.getByRole('button', { name: /老师课堂叮嘱与考试范围/ });
    expect(toggle).toHaveAttribute('aria-expanded', 'true');
    expect(screen.getByText('三次握手必考')).toBeVisible();
    expect(screen.getAllByText('必考').length).toBeGreaterThan(0);
    expect(screen.getByText('00:12–00:15')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: /课后作业做第三章/ }));
    expect(props.onPreview).toHaveBeenCalledWith({
      id: 32, pointId: undefined, evType: 'VIDEO_ASR',
      locatorJson: JSON.stringify({ materialId: 5, startMs: 12000, endMs: 15000 }),
      snippet: '课后作业做第三章', status: 'DONE', reason: null,
    }, '课后作业做第三章');

    fireEvent.click(screen.getByRole('button', { name: /老师强调 · 必考 00:05/ }));
    expect(props.onPreview).toHaveBeenLastCalledWith({
      id: 31, pointId: 11, evType: 'VIDEO_ASR',
      locatorJson: JSON.stringify({ materialId: 5, startMs: 5000, endMs: 9000 }),
      snippet: '三次握手必考', status: 'DONE', reason: null,
    }, 'TCP 握手');
    expect(props.onPreview).toHaveBeenCalledTimes(2);

    fireEvent.click(toggle);
    expect(toggle).toHaveAttribute('aria-expanded', 'false');
    expect(screen.queryByRole('button', { name: /课后作业做第三章/ })).toBeNull();
    expect(screen.getByRole('button', { name: /老师强调 · 必考 00:05/ })).toBeVisible();

    fireEvent.click(toggle);
    expect(toggle).toHaveAttribute('aria-expanded', 'true');
    expect(screen.getByRole('button', { name: /课后作业做第三章/ })).toBeVisible();
  });

  it('没有课堂叮嘱时不渲染顶部面板', () => {
    render(<NotesView {...noteProps()} />);
    expect(screen.queryByRole('button', { name: /老师课堂叮嘱与考试范围/ })).toBeNull();
  });

  it('在有考频命中的考点卡片渲染考频徽章与年份胶囊', () => {
    render(<NotesView {...noteProps()} pack={packWithFrequency} />);

    const tcpCard = screen.getByRole('article', { name: 'TCP 握手' });
    const badge = within(tcpCard).getByRole('button', { name: /真题 2 份 · 共 5 题/ });
    expect(badge).toHaveAttribute('aria-expanded', 'false');
    const years = within(tcpCard).getByRole('list', { name: 'TCP 握手的命中考试年份' });
    expect(within(years).getByText('2024')).toBeVisible();
    expect(within(years).getByText('2023')).toBeVisible();

    const httpCard = screen.getByRole('article', { name: 'HTTP 缓存' });
    expect(within(httpCard).getByRole('button', { name: /题库 1 份 · 共 2 题/ })).toBeVisible();
    expect(within(httpCard).getByText('2022')).toBeVisible();

    const congestionCard = screen.getByRole('article', { name: 'TCP 拥塞控制' });
    expect(within(congestionCard).queryByRole('button', { name: /份 · 共 .* 题/ })).toBeNull();
  });

  it('按考频降序与章节序排布考点，并叠加真题高频筛选', () => {
    render(<NotesView {...noteProps()} pack={packWithFrequency} />);
    const labels = () => screen.getAllByRole('article').map((card) => card.getAttribute('aria-label'));
    expect(labels()).toEqual(['TCP 握手', 'TCP 拥塞控制', 'HTTP 缓存']);

    const defaultSort = screen.getByRole('button', { name: '默认章节序' });
    const heatSort = screen.getByRole('button', { name: '考频高优先' });
    expect(defaultSort).toHaveAttribute('aria-pressed', 'true');
    fireEvent.click(heatSort);
    expect(heatSort).toHaveAttribute('aria-pressed', 'true');
    expect(defaultSort).toHaveAttribute('aria-pressed', 'false');
    expect(labels()).toEqual(['HTTP 缓存', 'TCP 拥塞控制', 'TCP 握手']);

    const highFrequency = screen.getByRole('button', { name: '真题高频' });
    expect(highFrequency).toHaveAttribute('aria-pressed', 'false');
    fireEvent.click(highFrequency);
    expect(highFrequency).toHaveAttribute('aria-pressed', 'true');
    expect(labels()).toEqual(['TCP 握手']);

    fireEvent.change(screen.getByRole('searchbox'), { target: { value: 'HTTP' } });
    expect(screen.getByText('没有符合条件的考点。')).toBeVisible();
    fireEvent.change(screen.getByRole('searchbox'), { target: { value: '握手' } });
    expect(labels()).toEqual(['TCP 握手']);
    fireEvent.click(screen.getByRole('button', { name: '待确认' }));
    expect(screen.getByText('没有符合条件的考点。')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '全部' }));
    expect(labels()).toEqual(['TCP 握手']);

    fireEvent.click(highFrequency);
    expect(labels()).toEqual(['TCP 握手', 'TCP 拥塞控制', 'HTTP 缓存'].filter((name) => name.includes('握手')));
    fireEvent.change(screen.getByRole('searchbox'), { target: { value: '' } });
    expect(labels()).toEqual(['HTTP 缓存', 'TCP 拥塞控制', 'TCP 握手']);
  });

  it('点击考频徽章懒加载并缓存关联原题，点击原题跳转原卷预览', async () => {
    vi.mocked(listQuestions).mockImplementation(async (materialId) =>
      materialId === 8 ? examMaterialQuestions : quizMaterialQuestions);
    const props = { ...noteProps(), pack: packWithFrequency };
    render(<NotesView {...props} />);

    const tcpCard = screen.getByRole('article', { name: 'TCP 握手' });
    const badge = within(tcpCard).getByRole('button', { name: /真题 2 份 · 共 5 题/ });
    fireEvent.click(badge);
    expect(badge).toHaveAttribute('aria-expanded', 'true');
    expect(listQuestions).toHaveBeenCalledTimes(1);
    expect(listQuestions).toHaveBeenCalledWith(8, expect.any(AbortSignal));

    const panel = within(tcpCard).getByRole('region', { name: '关联历年原题' });
    expect(within(panel).getByText('往年原题重现')).toBeVisible();
    expect(within(panel).getByText('与 2024 真题第 1 题考点一致')).toBeVisible();
    const row = await within(panel).findByRole('button', { name: /第 3 题/ });
    expect(within(row).getByText('简述 TCP 三次握手过程。')).toBeVisible();

    fireEvent.click(row);
    expect(props.onPreview).toHaveBeenCalledWith({
      id: 101,
      pointId: 11,
      evType: 'PAST_EXAM',
      locatorJson: JSON.stringify({ materialId: 8, question: '3' }),
      snippet: '简述 TCP 三次握手过程。',
      status: 'DONE',
      reason: '与 2024 真题第 1 题考点一致',
    }, 'TCP 握手');

    fireEvent.click(badge);
    expect(badge).toHaveAttribute('aria-expanded', 'false');
    expect(within(tcpCard).queryByRole('region', { name: '关联历年原题' })).toBeNull();
    fireEvent.click(badge);
    expect(await within(tcpCard).findByRole('button', { name: /第 3 题/ })).toBeVisible();
    expect(listQuestions).toHaveBeenCalledTimes(1);

    const httpCard = screen.getByRole('article', { name: 'HTTP 缓存' });
    fireEvent.click(within(httpCard).getByRole('button', { name: /题库 1 份 · 共 2 题/ }));
    expect(await within(httpCard).findByRole('button', { name: /第 2 题/ })).toBeVisible();
    expect(listQuestions).toHaveBeenCalledTimes(2);
    expect(listQuestions).toHaveBeenLastCalledWith(9, expect.any(AbortSignal));
    expect(vi.mocked(listQuestions).mock.calls.filter(([materialId]) => materialId === 8)).toHaveLength(1);
  });

  it('打开重算考频弹窗仅展示已就绪题库材料，提交成功后更新笔记并关闭弹窗', async () => {
    const refreshedPack: PackView = {
      ...packWithFrequency,
      points: packWithFrequency.points.map(({ point, evidences }) =>
        point.id === 11 ? { point: { ...point, examPaperHits: 4, totalQuestionHits: 9 }, evidences } : { point, evidences }),
    };
    vi.mocked(refreshPackExamFrequency).mockResolvedValue(refreshedPack);
    const props = { ...noteProps(), pack: packWithFrequency, materials: readyMaterials };
    render(<NotesView {...props} />);

    const trigger = screen.getByRole('button', { name: '补充试卷重算考频' });
    fireEvent.click(trigger);
    const dialog = screen.getByRole('dialog', { name: '补充试卷重算考频' });
    expect(within(dialog).getByRole('button', { name: '关闭重算考频弹窗' })).toHaveFocus();
    expect(listMaterials).not.toHaveBeenCalled();
    expect(within(dialog).getByRole('button', { name: /2024 年期末考试真题/ })).toBeVisible();
    expect(within(dialog).getByRole('button', { name: /第三章章节习题/ })).toBeVisible();
    expect(within(dialog).getByRole('button', { name: /配套作业/ })).toBeVisible();
    expect(within(dialog).queryByRole('button', { name: /课堂录像/ })).toBeNull();
    expect(within(dialog).queryByRole('button', { name: /处理中的模拟卷/ })).toBeNull();

    const examMaterial = within(dialog).getByRole('button', { name: /2024 年期末考试真题/ });
    fireEvent.click(examMaterial);
    expect(examMaterial).toHaveAttribute('aria-pressed', 'true');
    fireEvent.click(within(dialog).getByRole('button', { name: /第三章章节习题/ }));
    fireEvent.click(within(dialog).getByRole('button', { name: /开始重算考频/ }));

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(refreshPackExamFrequency).toHaveBeenCalledWith('run-1', [21, 22]);
    expect(props.onPackUpdated).toHaveBeenCalledWith(refreshedPack);
    expect(props.onQuotaChanged).toHaveBeenCalledOnce();
    expect(toastMock).toHaveBeenCalledWith('考频已重算。', 'success');
    expect(trigger).toHaveFocus();
    expect(await screen.findByRole('button', { name: /真题 4 份 · 共 9 题/ })).toBeVisible();
  });

  it('未传入材料列表时在打开重算考频弹窗后懒加载 listMaterials', async () => {
    vi.mocked(listMaterials).mockResolvedValue(readyMaterials);
    const props = { ...noteProps(), pack: packWithFrequency };
    render(<NotesView {...props} />);
    expect(listMaterials).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole('button', { name: '补充试卷重算考频' }));
    const dialog = screen.getByRole('dialog', { name: '补充试卷重算考频' });
    expect(await within(dialog).findByRole('button', { name: /2024 年期末考试真题/ })).toBeVisible();
    expect(listMaterials).toHaveBeenCalledWith(expect.any(AbortSignal));
    expect(within(dialog).getByRole('button', { name: /第三章章节习题/ })).toBeVisible();
    expect(within(dialog).queryByRole('button', { name: /课堂录像/ })).toBeNull();
  });

  it('重算考频额度耗尽时给出提示并提供设置入口', async () => {
    vi.mocked(refreshPackExamFrequency).mockRejectedValue(
      new ApiError('今日额度已用完。', 429, 'QUOTA_EXHAUSTED'),
    );
    const props = { ...noteProps(), pack: packWithFrequency, materials: readyMaterials };
    render(<NotesView {...props} />);

    fireEvent.click(screen.getByRole('button', { name: '补充试卷重算考频' }));
    const dialog = screen.getByRole('dialog', { name: '补充试卷重算考频' });
    fireEvent.click(within(dialog).getByRole('button', { name: /2024 年期末考试真题/ }));
    fireEvent.click(within(dialog).getByRole('button', { name: /开始重算考频/ }));

    expect(await within(dialog).findByRole('alert')).toHaveTextContent('今日额度已用完。');
    expect(dialog).toBeVisible();
    expect(props.onPackUpdated).not.toHaveBeenCalled();
    expect(props.onQuotaChanged).not.toHaveBeenCalled();
    fireEvent.click(within(dialog).getByRole('button', { name: '打开设置' }));
    expect(props.onOpenSettings).toHaveBeenCalledOnce();
  });

  it.each(['关闭按钮', 'Esc', '遮罩'] as const)('通过%s关闭重算考频弹窗并把焦点还给入口', (method) => {
    const props = { ...noteProps(), pack: packWithFrequency, materials: readyMaterials };
    render(<NotesView {...props} />);
    const trigger = screen.getByRole('button', { name: '补充试卷重算考频' });
    fireEvent.click(trigger);
    const dialog = screen.getByRole('dialog', { name: '补充试卷重算考频' });

    if (method === '关闭按钮') {
      fireEvent.click(within(dialog).getByRole('button', { name: '关闭重算考频弹窗' }));
    }
    if (method === 'Esc') {
      fireEvent(dialog, new Event('cancel', { cancelable: true }));
    }
    if (method === '遮罩') {
      vi.spyOn(dialog, 'getBoundingClientRect').mockReturnValue(new DOMRect(50, 50, 300, 250));
      const backdrop = { clientX: 20, clientY: 80 };
      fireEvent.mouseDown(dialog, backdrop);
      fireEvent.click(dialog, backdrop);
    }

    expect(screen.queryByRole('dialog')).toBeNull();
    expect(trigger).toHaveFocus();
  });

  it('从复习包初始化已掌握考点并随服务端进度重同步', () => {
    const { rerender } = render(<NotesView {...noteProps()} pack={{ ...pack, masteredPointIds: [11] }} />);
    expect(screen.getByText('已掌握 1 / 2 个考点 · 50%')).toBeVisible();
    expect(screen.getByRole('progressbar', { name: '考点掌握进度' })).toHaveAttribute('value', '50');
    expect(screen.getByRole('button', { name: '取消已掌握：TCP 握手' })).toHaveAttribute('aria-pressed', 'true');

    rerender(<NotesView {...noteProps()} pack={{ ...pack, masteredPointIds: [11, 12] }} />);
    expect(screen.getByText('已掌握 2 / 2 个考点 · 100%')).toBeVisible();
    expect(screen.getByRole('progressbar', { name: '考点掌握进度' })).toHaveAttribute('value', '100');
    expect(screen.getByText('剩余未掌握 0 分钟')).toBeVisible();
  });

  it('标记已掌握时调用接口并更新章节百分比与总进度条', async () => {
    vi.mocked(setPointMastery).mockResolvedValueOnce({
      runId: 'run-1', pointId: 11, mastered: true, masteredPointIds: [11],
    });
    render(<NotesView {...noteProps()} />);

    expect(screen.getByText('已掌握 0 / 2 个考点 · 0%')).toBeVisible();
    expect(screen.getByText('全篇预计 约 1 分钟')).toBeVisible();
    expect(screen.getByText('剩余未掌握 约 1 分钟')).toBeVisible();
    expect(screen.getByRole('progressbar', { name: '考点掌握进度' })).toHaveAttribute('value', '0');
    const toc = screen.getByRole('navigation', { name: '章节目录' });
    expect(within(toc).getAllByText('0/1 · 0%')).toHaveLength(2);
    expect(within(toc).getAllByText('约 1 分钟')).toHaveLength(2);

    const card = screen.getByRole('article', { name: 'TCP 握手' });
    expect(within(card).getByText('约 1 分钟')).toBeVisible();
    const toggle = within(card).getByRole('button', { name: '标记已掌握：TCP 握手' });
    expect(toggle).toHaveAttribute('aria-pressed', 'false');
    expect(toggle).toHaveTextContent('已掌握');

    fireEvent.click(toggle);
    expect(setPointMastery).toHaveBeenCalledWith('run-1', 11, true);
    expect(await screen.findByText('已掌握 1 / 2 个考点 · 50%')).toBeVisible();
    expect(screen.getByRole('progressbar', { name: '考点掌握进度' })).toHaveAttribute('value', '50');
    expect(within(card).getByRole('button', { name: '取消已掌握：TCP 握手' })).toHaveAttribute('aria-pressed', 'true');
    expect(within(toc).getByText('已完成')).toBeVisible();
    expect(within(toc).getByText('0/1 · 0%')).toBeVisible();
    expect(toastMock).not.toHaveBeenCalled();
  });

  it('掌握接口失败时回滚状态并提示错误', async () => {
    vi.mocked(setPointMastery).mockRejectedValueOnce(new Error('网络异常，请稍后重试。'));
    render(<NotesView {...noteProps()} />);

    const toggle = screen.getByRole('button', { name: '标记已掌握：TCP 握手' });
    fireEvent.click(toggle);
    expect(setPointMastery).toHaveBeenCalledWith('run-1', 11, true);
    expect(await screen.findByRole('button', { name: '标记已掌握：TCP 握手' }))
      .toHaveAttribute('aria-pressed', 'false');
    expect(screen.getByText('已掌握 0 / 2 个考点 · 0%')).toBeVisible();
    expect(screen.getByRole('progressbar', { name: '考点掌握进度' })).toHaveAttribute('value', '0');
    expect(toastMock).toHaveBeenCalledWith('网络异常，请稍后重试。', 'error');
  });

  it('传入三栏对照开关时渲染胶囊按钮并触发切换', () => {
    const onToggleThreePane = vi.fn();
    const props = noteProps();
    const { rerender } = render(<NotesView {...props} threePane={false} onToggleThreePane={onToggleThreePane} />);
    const toggle = screen.getByRole('button', { name: '三栏对照' });
    expect(toggle).toHaveAttribute('aria-pressed', 'false');
    fireEvent.click(toggle);
    expect(onToggleThreePane).toHaveBeenCalledOnce();

    rerender(<NotesView {...props} threePane onToggleThreePane={onToggleThreePane} />);
    expect(screen.getByRole('button', { name: '三栏对照' })).toHaveAttribute('aria-pressed', 'true');
  });

  it('切换到闪卡页签时按需加载进度并展示闪卡片', async () => {
    vi.mocked(getFlashcardProgress).mockResolvedValue({ runId: 'run-1', items: [] });
    render(<NotesView {...noteProps()} />);
    expect(getFlashcardProgress).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole('button', { name: '闪卡' }));
    expect(screen.getByRole('button', { name: '闪卡' })).toHaveAttribute('aria-pressed', 'true');
    expect(getFlashcardProgress).toHaveBeenCalledWith('run-1', expect.any(AbortSignal));
    expect(await screen.findByRole('button', { name: '点击翻看答案' })).toBeVisible();
    expect(screen.getByText('第 1 / 2 张 · 今日待复习 2 张')).toBeVisible();
    expect(screen.getByText(/TCP 握手/)).toBeVisible();
  });
});
