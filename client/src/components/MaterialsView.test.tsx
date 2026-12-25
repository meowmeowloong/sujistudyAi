import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError, deleteMaterial, getMaterial, listQuestions, ocrMaterialPages, prepareMaterial, recognizeQuestionImages } from '../api';
import type { Material } from '../api';
import MaterialsView from './MaterialsView';
import { ToastProvider } from './Toast';
import { useState } from 'react';

const uploaded: Material = { id: 5, title: '操作系统 新课件', materialType: 'SLIDE', status: 'PROCESSING' };

vi.mock('../MaterialUpload', () => ({
  default: ({ onUploaded }: { onUploaded: (material: Material) => void }) =>
    <button type="button" onClick={() => onUploaded(uploaded)}>完成上传</button>,
}));
vi.mock('../api', async (importOriginal) => ({
  ...await importOriginal<typeof import('../api')>(),
  deleteMaterial: vi.fn(), getMaterial: vi.fn(), prepareMaterial: vi.fn(), listQuestions: vi.fn(),
  ocrMaterialPages: vi.fn(),
  recognizeQuestionImages: vi.fn(),
}));

const materials: Material[] = [
  { id: 1, title: '操作系统 第一章', materialType: 'LECTURE_PDF', status: 'READY' },
  { id: 2, title: '操作系统 第二章', materialType: 'LECTURE_PDF', status: 'READY' },
  { id: 3, title: '操作系统 第三章', materialType: 'LECTURE_PDF', status: 'FAILED', preprocessError: '文档解析失败' },
  { id: 4, title: '操作系统 课堂录像', materialType: 'VIDEO', status: 'READY' },
];

const common = {
  userId: 7, materials, loading: false, loadError: '', busy: false, history: null, generation: null,
  onGenerate: vi.fn(), onRefresh: vi.fn(), onOpenSummary: vi.fn(), onPreviewMaterial: vi.fn(), onFilterChange: vi.fn(),
  onMaterialDeleted: vi.fn(), active: true,
  isMaterialDeleted: () => false,
};

function group(name: string) {
  return screen.getByRole('region', { name });
}

function renderWithDelete(items: Material[]) {
  const deleted = new Set<number>();
  function Library() {
    const [entries, setEntries] = useState(items);
    return <MaterialsView {...common} materials={entries} isMaterialDeleted={(id) => deleted.has(id)} onMaterialDeleted={(id) => {
      deleted.add(id);
      setEntries((list) => list.filter((material) => material.id !== id));
    }} />;
  }
  return render(<ToastProvider><Library /></ToastProvider>);
}

describe('材料库', () => {
  afterEach(() => {
    vi.resetAllMocks();
    vi.useRealTimers();
  });

  it('首次加载按视频、讲义和真题与练习展示分隔行，标记元信息、状态及进度', () => {
    const { rerender } = render(<MaterialsView {...common} materials={[]} loading />);
    const createdAt = '2026-12-05T15:30:00';
    rerender(<MaterialsView {...common} materials={[
      { ...materials[0], pageCount: 12 }, ...materials.slice(1, 3),
      { ...materials[3], durationSec: 62, createdAt },
      { id: 6, title: '操作系统 课堂录像二', materialType: 'VIDEO', status: 'PROCESSING', preprocessStage: 'FRAMES' },
      { id: 7, title: '期末试卷', materialType: 'PAST_EXAM', status: 'READY' },
      { id: 8, title: '练习一', materialType: 'QUIZ', status: 'READY' },
    ]} />);

    expect(screen.getByRole('heading', { level: 1, name: '材料库' })).toBeVisible();
    expect(screen.getByText('7 份材料 · 5 份已就绪 · 1 份处理中')).toBeVisible();
    expect(screen.getAllByRole('heading', { level: 2 }).map((node) => node.textContent)).toEqual(['视频2 份', '讲义3 份', '真题与练习2 份']);
    expect(screen.queryByRole('button', { name: '展开全部' })).toBeNull();
    expect(within(group('讲义')).getAllByRole('checkbox')).toHaveLength(3);
    expect(within(group('真题与练习')).getAllByRole('checkbox')).toHaveLength(2);
    expect(within(group('讲义')).getByText('讲义与笔记 · 12 页')).toBeVisible();

    const [ready, processing] = within(group('视频')).getAllByRole('listitem');
    expect(within(ready).getByText(/视频 · 01:02/)).toBeVisible();
    expect(ready.querySelector('time')).toHaveAttribute('datetime', createdAt);
    expect(within(ready).getByText('已就绪')).toHaveAttribute('data-status', 'ready');
    expect(ready.querySelector('progress')).toHaveAttribute('value', '100');
    expect(within(processing).getByRole('status')).toHaveTextContent('关键帧识别');
    expect(processing.querySelector('progress')).not.toHaveAttribute('value');
    expect(group('视频').querySelector('.badge')).toBeNull();
    expect(within(within(group('视频')).getByRole('heading', { level: 2 })).getByRole('button')).toHaveAttribute('aria-expanded', 'true');
  });

  it('标题区与工具条是玻璃胶囊，行内操作是胶囊按钮，状态文字保持纯文字', () => {
    render(<MaterialsView {...common} />);

    const heading = screen.getByRole('heading', { level: 1, name: '材料库' }).closest('.heading-pill');
    expect(heading).toHaveClass('glass', 'heading-pill');
    expect(heading).toHaveTextContent('4 份材料 · 3 份已就绪 · 0 份处理中');

    const search = screen.getByRole('searchbox', { name: '搜索材料' }).closest('.control-pill');
    expect(search).toHaveClass('glass', 'control-pill');
    expect(screen.getByRole('button', { name: '材料状态' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '刷新材料' })).toHaveClass('glass', 'control-pill');
    expect(screen.getByText('4 份材料 · 3 份已就绪')).toHaveClass('glass', 'control-pill');

    expect(screen.getByRole('button', { name: '预览：操作系统 课堂录像' })).toHaveClass('action-pill');
    expect(screen.getByRole('button', { name: '删除：操作系统 课堂录像' })).toHaveClass('action-pill');
    expect(screen.getByRole('button', { name: '视频总结：操作系统 课堂录像' })).toHaveClass('action-pill');

    const status = within(group('视频')).getByText('已就绪');
    expect(status).toHaveClass('material-status');
    expect(status).not.toHaveClass('glass');
    expect(status.className).not.toMatch(/pill/);
    expect(status.parentElement).not.toHaveClass('glass');
    expect(within(group('讲义')).getByText('预处理失败').className).toBe('material-status');
  });

  it('按关键词显示材料，按组全选当前结果并保留已经选中的材料', () => {
    const onGenerate = vi.fn();
    render(<MaterialsView {...common} onGenerate={onGenerate} />);

    fireEvent.click(screen.getByRole('checkbox', { name: '操作系统 第一章' }));
    fireEvent.change(screen.getByRole('searchbox', { name: '搜索材料' }), { target: { value: '第二章' } });
    expect(screen.queryByRole('checkbox', { name: '操作系统 第一章' })).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: '全选本组：讲义' }));
    fireEvent.click(screen.getByRole('button', { name: '生成复习笔记' }));
    expect(onGenerate).toHaveBeenLastCalledWith([1, 2]);

    fireEvent.click(screen.getByRole('button', { name: '取消全选：讲义' }));
    fireEvent.click(screen.getByRole('button', { name: '生成复习笔记' }));
    expect(onGenerate).toHaveBeenLastCalledWith([1]);
  });

  it('支持全选材料、取消全选与分组折叠，且筛选时保留已选中的隐藏材料', () => {
    const onGenerate = vi.fn();
    render(<MaterialsView {...common} onGenerate={onGenerate} />);

    fireEvent.click(screen.getByRole('button', { name: '全选材料' }));
    expect(screen.getByText('已选 3 份材料')).toBeVisible();
    expect(screen.getByRole('button', { name: '取消全选' })).toBeVisible();

    fireEvent.change(screen.getByRole('searchbox', { name: '搜索材料' }), { target: { value: '录像' } });
    fireEvent.click(screen.getByRole('button', { name: '取消全选' }));
    expect(screen.getByText('已选 2 份材料')).toBeVisible();

    fireEvent.change(screen.getByRole('searchbox', { name: '搜索材料' }), { target: { value: '' } });
    const lectureToggle = within(within(group('讲义')).getByRole('heading', { level: 2 })).getByRole('button');
    expect(lectureToggle).toHaveAttribute('aria-expanded', 'true');
    const listId = lectureToggle.getAttribute('aria-controls')!;
    const lectureList = document.getElementById(listId)!;
    fireEvent.click(lectureToggle);
    expect(lectureToggle).toHaveAttribute('aria-expanded', 'false');
    expect(lectureList).toHaveAttribute('hidden');
    fireEvent.click(lectureToggle);
    expect(lectureToggle).toHaveAttribute('aria-expanded', 'true');
    expect(lectureList).not.toHaveAttribute('hidden');

    fireEvent.click(screen.getByRole('button', { name: '生成复习笔记' }));
    expect(onGenerate).toHaveBeenLastCalledWith([1, 2]);
  });

  it('待续传材料显示未完成上传且不可选为笔记来源', () => {
    render(<MaterialsView {...common} materials={[
      { id: 6, title: '章节讲义', materialType: 'LECTURE_PDF', status: 'CREATED' },
    ]} />);
    expect(screen.getByText('未完成上传')).toBeVisible();
    expect(screen.getByRole('checkbox', { name: '章节讲义' })).toBeDisabled();
  });

  it('搜索与状态筛选只显示命中的材料并保留全库统计', () => {
    render(<MaterialsView {...common} />);
    fireEvent.change(screen.getByRole('searchbox', { name: '搜索材料' }), { target: { value: '录像' } });
    expect(group('视频')).toBeVisible();
    expect(screen.getByRole('checkbox', { name: '操作系统 课堂录像' })).toBeEnabled();
    expect(screen.queryByRole('region', { name: '讲义' })).toBeNull();

    fireEvent.change(screen.getByRole('searchbox', { name: '搜索材料' }), { target: { value: '' } });
    fireEvent.click(screen.getByRole('button', { name: '材料状态' }));
    fireEvent.click(screen.getByRole('option', { name: '失败' }));
    expect(group('讲义')).toBeVisible();
    expect(screen.getByRole('checkbox', { name: '操作系统 第三章' })).toBeDisabled();
    expect(screen.queryByRole('checkbox', { name: '操作系统 第一章' })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: '材料状态' }));
    fireEvent.click(screen.getByRole('option', { name: '就绪' }));
    expect(screen.getByRole('checkbox', { name: '操作系统 第一章' })).toBeEnabled();
    expect(screen.queryByRole('checkbox', { name: '操作系统 第三章' })).toBeNull();
    expect(screen.getByText('4 份材料 · 3 份已就绪 · 0 份处理中')).toBeVisible();
  });

  it('自动显示上传回执和后来入列的材料，保留材料轮询后的选中状态', () => {
    const onCountChange = vi.fn();
    const props = { ...common, onCountChange };
    const { rerender } = render(<MaterialsView {...props} />);
    fireEvent.click(screen.getByRole('checkbox', { name: '操作系统 第一章' }));
    fireEvent.click(screen.getByRole('button', { name: '完成上传' }));
    expect(screen.getByRole('checkbox', { name: uploaded.title })).toBeDisabled();
    expect(onCountChange).toHaveBeenLastCalledWith(5);
    const status = screen.getByText('排队中');
    expect(status).toHaveAttribute('data-status', 'processing');
    expect(status).toHaveAttribute('role', 'status');
    const progress = status.closest('.material-details')?.querySelector('progress.material-progress');
    expect(progress).toBeInTheDocument();
    expect(progress).not.toHaveAttribute('value');

    const processing = { ...materials[0], status: 'PROCESSING' };
    const readyUpload = { ...uploaded, status: 'READY' };
    const addedToList: Material = { id: 6, title: '新课堂录像', materialType: 'VIDEO', status: 'FAILED' };
    rerender(<MaterialsView {...props} materials={[processing, ...materials.slice(1), readyUpload, addedToList]} />);
    expect(within(group('讲义')).getByRole('checkbox', { name: uploaded.title })).toBeEnabled();
    expect(within(group('视频')).getByRole('checkbox', { name: addedToList.title })).toBeDisabled();
    expect(screen.getByText('已选 0 份材料')).toBeVisible();
    expect(onCountChange).toHaveBeenLastCalledWith(6);
    rerender(<MaterialsView {...props} materials={[...materials, readyUpload, addedToList]} />);
    expect(screen.getByText('已选 1 份材料')).toBeVisible();
  });

  it('压缩包拆分后容器 ID 从服务端列表消失时，自动清除幽灵排队回执', () => {
    const splitA: Material = { id: 120, title: '20级真题.md', materialType: 'PAST_EXAM', status: 'READY' };
    const splitB: Material = { id: 121, title: '真题汇总.md', materialType: 'PAST_EXAM', status: 'READY' };
    const { rerender } = render(<MaterialsView {...common} materials={materials} />);
    fireEvent.click(screen.getByRole('button', { name: '完成上传' }));
    expect(screen.getByText('排队中')).toBeVisible();
    rerender(<MaterialsView {...common} materials={[...materials, splitA, splitB]} />);
    expect(screen.queryByText('排队中')).toBeNull();
    expect(screen.queryByText(uploaded.title)).toBeNull();
    expect(screen.getByText(splitA.title)).toBeVisible();
    expect(screen.getByText(splitB.title)).toBeVisible();
  });

  it('例题图片按题识别，刷新后显示识别文字且不自动处理其他题', async () => {
    vi.mocked(listQuestions).mockResolvedValue([
      { id: 1, questionNo: '1', stem: 'R3 需要哪些协议？', optionsJson: null, answer: null, section: null,
        imageRefsJson: '["assets/r3.png"]' },
      { id: 2, questionNo: '2', stem: '另一道题', optionsJson: null, answer: null, section: null,
        imageRefsJson: '["assets/other.png"]' },
    ]);
    vi.mocked(recognizeQuestionImages).mockResolvedValue({ questionId: 1, recognizedImages: 1, skippedImages: 0 });
    vi.mocked(listQuestions).mockResolvedValueOnce([
      { id: 1, questionNo: '1', stem: 'R3 需要哪些协议？', optionsJson: null, answer: null, section: null,
        imageRefsJson: '["assets/r3.png"]' },
      { id: 2, questionNo: '2', stem: '另一道题', optionsJson: null, answer: null, section: null,
        imageRefsJson: '["assets/other.png"]' },
    ]).mockResolvedValueOnce([
      { id: 1, questionNo: '1', stem: 'R3 需要哪些协议？\n\nOSPF 与 BGP。', optionsJson: null, answer: null, section: null,
        imageRefsJson: '["assets/r3.png"]' },
      { id: 2, questionNo: '2', stem: '另一道题', optionsJson: null, answer: null, section: null,
        imageRefsJson: '["assets/other.png"]' },
    ]);
    render(<ToastProvider><MaterialsView {...common} /></ToastProvider>);
    fireEvent.click(screen.getByRole('button', { name: '例题：操作系统 第一章' }));
    const first = (await screen.findByText('R3 需要哪些协议？')).closest('li')!;
    fireEvent.click(within(first).getByRole('button', { name: '识别题目图片' }));

    expect(await screen.findByText(/OSPF 与 BGP/)).toBeVisible();
    expect(recognizeQuestionImages).toHaveBeenCalledOnce();
    expect(recognizeQuestionImages).toHaveBeenCalledWith(1, 1);
  });

  it('可取消单条删除，也可确认后移除材料、选中项与已打开的例题', async () => {
    vi.mocked(listQuestions).mockResolvedValue([
      { id: 1, questionNo: '1', stem: '课程例题内容', optionsJson: null, answer: null, section: null },
    ]);
    let resolveDelete!: () => void;
    vi.mocked(deleteMaterial).mockImplementation(() => new Promise<void>((resolve) => { resolveDelete = resolve; }));
    renderWithDelete(materials);
    fireEvent.click(screen.getByRole('checkbox', { name: '操作系统 第一章' }));
    fireEvent.click(screen.getByRole('button', { name: '例题：操作系统 第一章' }));
    expect(await screen.findByText('课程例题内容')).toBeVisible();
    const trigger = screen.getByRole('button', { name: '删除：操作系统 第一章' });

    fireEvent.click(trigger);
    const dialog = () => within(screen.getByRole('alertdialog', { name: '删除材料' }));
    expect(dialog().getByRole('button', { name: '取消' })).toHaveFocus();
    fireEvent.click(dialog().getByRole('button', { name: '取消' }));
    expect(screen.queryByRole('alertdialog')).toBeNull();
    expect(trigger).toHaveFocus();
    expect(deleteMaterial).not.toHaveBeenCalled();

    fireEvent.click(trigger);
    const confirm = dialog().getByRole('button', { name: '确认删除' });
    fireEvent.click(confirm);
    expect(trigger).toBeDisabled();
    expect(confirm).toBeDisabled();
    fireEvent.click(confirm);
    expect(vi.mocked(deleteMaterial).mock.calls).toEqual([[1]]);
    await act(async () => { resolveDelete(); });
    expect(screen.queryByRole('alertdialog')).toBeNull();
    expect(screen.queryByRole('checkbox', { name: '操作系统 第一章' })).toBeNull();
    expect(screen.queryByText('课程例题内容')).toBeNull();
    expect(screen.getByText('已选 0 份材料')).toBeVisible();
    expect(screen.getByText('已删除材料。')).toBeVisible();
  });

  it('清理失败材料覆盖所有筛选结果，逐条移除成功项并回报部分失败', async () => {
    const failedVideo: Material = { ...materials[3], status: 'FAILED' };
    let rejectVideo!: (error: Error) => void;
    vi.mocked(deleteMaterial).mockImplementation((id) => id === failedVideo.id
      ? new Promise<void>((_resolve, reject) => { rejectVideo = reject; }) : Promise.resolve());
    renderWithDelete([...materials.slice(0, 3), failedVideo]);
    fireEvent.change(screen.getByRole('searchbox', { name: '搜索材料' }), { target: { value: '第三章' } });
    fireEvent.click(screen.getByRole('button', { name: '一键清理失败项' }));
    const dialog = within(screen.getByRole('alertdialog', { name: '清理失败材料' }));
    expect(dialog.getByText(/2 份/)).toBeVisible();
    fireEvent.click(dialog.getByRole('button', { name: '确认删除' }));
    await waitFor(() => expect(vi.mocked(deleteMaterial).mock.calls).toEqual([[3], [4]]));
    expect(screen.queryByRole('checkbox', { name: '操作系统 第三章' })).toBeNull();
    await act(async () => { rejectVideo(new Error('网络异常')); });

    expect(screen.getByText('已删除 1 份材料，1 份删除失败。')).toBeVisible();
    expect(screen.getByRole('button', { name: '一键清理失败项' })).toBeEnabled();
    fireEvent.change(screen.getByRole('searchbox', { name: '搜索材料' }), { target: { value: '录像' } });
    expect(screen.getByRole('checkbox', { name: '操作系统 课堂录像' })).toBeVisible();
  });

  it('删除后忽略同一材料晚到的上传回执', async () => {
    vi.mocked(deleteMaterial).mockResolvedValue(undefined);
    renderWithDelete([{ ...uploaded, status: 'CREATED' }]);
    fireEvent.click(screen.getByRole('button', { name: `删除：${uploaded.title}` }));
    fireEvent.click(within(screen.getByRole('alertdialog')).getByRole('button', { name: '确认删除' }));
    expect(await screen.findByText('已删除材料。')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '完成上传' }));
    expect(screen.queryByRole('region', { name: '讲义' })).toBeNull();
    expect(common.onRefresh).not.toHaveBeenCalled();
  });

  it('先读取失败材料的最新状态，再提交重试并刷新列表', async () => {
    vi.mocked(getMaterial).mockResolvedValue(materials[2]);
    vi.mocked(prepareMaterial).mockResolvedValue({ ...materials[2], status: 'PROCESSING', preprocessError: null });
    const onRefresh = vi.fn();
    render(<MaterialsView {...common} onRefresh={onRefresh} />);
    expect(screen.getByRole('checkbox', { name: '操作系统 第三章' })).toBeDisabled();
    fireEvent.click(screen.getByRole('button', { name: '重试预处理：操作系统 第三章' }));

    await waitFor(() => expect(onRefresh).toHaveBeenCalled());
    expect(getMaterial).toHaveBeenCalledWith(3, expect.any(AbortSignal));
    expect(prepareMaterial).toHaveBeenCalledWith(3);
    expect(screen.queryByRole('button', { name: '重试预处理：操作系统 第三章' })).not.toBeInTheDocument();
    expect(screen.getByText('排队中')).toBeInTheDocument();
  });

  it('重试时发现材料已经可用，直接更新材料状态', async () => {
    vi.mocked(getMaterial).mockResolvedValue({ ...materials[2], status: 'READY', preprocessError: null });
    const onRefresh = vi.fn();
    render(<MaterialsView {...common} onRefresh={onRefresh} />);
    fireEvent.click(screen.getByRole('button', { name: '重试预处理：操作系统 第三章' }));

    await waitFor(() => expect(screen.getByRole('checkbox', { name: '操作系统 第三章' })).toBeEnabled());
    expect(prepareMaterial).not.toHaveBeenCalled();
    expect(onRefresh).toHaveBeenCalled();
  });

  it('对非 Markdown 的就绪或失败文档提供补充识别页码入口，并展示已登记页码徽章', () => {
    render(<MaterialsView {...common} materials={[
      { id: 21, title: '扫描讲义', materialType: 'LECTURE_PDF', status: 'READY', ocrPagesSpec: '1-5, 8' },
      { id: 22, title: '期末真题', materialType: 'PAST_EXAM', status: 'FAILED', pageCount: 20 },
      { id: 23, title: '处理中的小测.pdf', materialType: 'QUIZ', status: 'PROCESSING' },
      { id: 24, title: '未完成作业', materialType: 'ASSIGNMENT', status: 'CREATED' },
      { id: 25, title: '复习笔记.md', materialType: 'LECTURE_PDF', status: 'READY' },
      { id: 26, title: '课程课件.pdf', materialType: 'SLIDE', status: 'READY' },
      { id: 27, title: '课堂录像', materialType: 'VIDEO', status: 'READY' },
    ]} />);

    expect(screen.getByRole('button', { name: '补充识别页码：扫描讲义' }))
      .toHaveAttribute('aria-haspopup', 'dialog');
    expect(screen.getByText('识别页码：1-5, 8')).toHaveClass('material-ocr-badge');
    expect(screen.getByRole('button', { name: '补充识别页码：期末真题' })).toBeVisible();
    expect(screen.queryByRole('button', { name: '补充识别页码：处理中的小测.pdf' })).toBeNull();
    expect(screen.queryByRole('button', { name: '补充识别页码：未完成作业' })).toBeNull();
    expect(screen.queryByRole('button', { name: '补充识别页码：复习笔记.md' })).toBeNull();
    expect(screen.queryByRole('button', { name: '补充识别页码：课程课件.pdf' })).toBeNull();
    expect(screen.queryByRole('button', { name: '补充识别页码：课堂录像' })).toBeNull();
  });

  it('补识弹窗填写页码范围并提交，成功后同步材料、提示识别页数并恢复焦点', async () => {
    vi.mocked(ocrMaterialPages).mockResolvedValue({
      material: {
        id: 1, title: '操作系统 第一章', materialType: 'LECTURE_PDF', status: 'READY',
        pageCount: 12, ocrPagesSpec: '1-3',
      },
      processedPages: [1, 2, 3],
      updatedBlocks: 4,
    });
    const onRefresh = vi.fn();
    render(<ToastProvider><MaterialsView {...common} onRefresh={onRefresh} /></ToastProvider>);
    const trigger = screen.getByRole('button', { name: '补充识别页码：操作系统 第一章' });
    trigger.focus();
    fireEvent.click(trigger);

    const dialog = within(screen.getByRole('dialog', { name: '补充识别页码' }));
    expect(dialog.getByText('操作系统 第一章')).toBeVisible();
    expect(dialog.getByText(/不限制识别页数/)).toBeVisible();
    const pages = dialog.getByLabelText('页码范围');
    expect(pages).toHaveValue('ALL');
    expect(pages).toHaveFocus();
    fireEvent.change(pages, { target: { value: ' 1-3 ' } });
    fireEvent.click(dialog.getByRole('button', { name: '开始识别' }));

    await waitFor(() => expect(ocrMaterialPages).toHaveBeenCalledWith(1, '1-3', expect.any(AbortSignal)));
    expect(await screen.findByText('已完成第 1、2、3 页视觉识别。')).toBeVisible();
    expect(screen.queryByRole('dialog', { name: '补充识别页码' })).toBeNull();
    expect(trigger).toHaveFocus();
    expect(onRefresh).toHaveBeenCalled();
    expect(screen.getByText('识别页码：1-3')).toBeVisible();
  });

  it('补识页码留空或点击全部页时按 ALL 提交，无识别页时给出完成提示', async () => {
    const first: Material = { ...materials[0], ocrPagesSpec: '2' };
    vi.mocked(ocrMaterialPages).mockResolvedValue({
      material: { ...first, ocrPagesSpec: 'ALL' },
      processedPages: [],
      updatedBlocks: 0,
    });
    render(<ToastProvider><MaterialsView {...common} materials={[first]} /></ToastProvider>);
    fireEvent.click(screen.getByRole('button', { name: '补充识别页码：操作系统 第一章' }));
    const dialog = within(screen.getByRole('dialog', { name: '补充识别页码' }));
    const pages = dialog.getByLabelText('页码范围');
    expect(pages).toHaveValue('2');
    fireEvent.click(dialog.getByRole('button', { name: '全部页' }));
    expect(pages).toHaveValue('ALL');
    fireEvent.change(pages, { target: { value: '   ' } });
    fireEvent.click(dialog.getByRole('button', { name: '开始识别' }));

    await waitFor(() => expect(ocrMaterialPages).toHaveBeenCalledWith(1, 'ALL', expect.any(AbortSignal)));
    expect(await screen.findByText('已完成补充识别。')).toBeVisible();
  });

  it('补识遇到 429 额度耗尽时可打开设置，普通错误留在弹窗，并支持关闭按钮、Esc 与点击遮罩恢复焦点', async () => {
    vi.mocked(ocrMaterialPages)
      .mockRejectedValueOnce(new ApiError('今日视觉识别额度已用完。', 429, 'QUOTA_EXHAUSTED'))
      .mockRejectedValueOnce(new Error('识别服务异常'));
    const onOpenSettings = vi.fn();
    render(<ToastProvider><MaterialsView {...common} onOpenSettings={onOpenSettings} /></ToastProvider>);
    const trigger = screen.getByRole('button', { name: '补充识别页码：操作系统 第一章' });

    fireEvent.click(trigger);
    let dialog = within(screen.getByRole('dialog', { name: '补充识别页码' }));
    fireEvent.click(dialog.getByRole('button', { name: '开始识别' }));
    expect(await dialog.findByText('今日视觉识别额度已用完。')).toBeVisible();
    fireEvent.click(dialog.getByRole('button', { name: '打开设置' }));
    expect(onOpenSettings).toHaveBeenCalledOnce();
    expect(screen.queryByRole('dialog', { name: '补充识别页码' })).toBeNull();
    expect(trigger).toHaveFocus();

    fireEvent.click(trigger);
    dialog = within(screen.getByRole('dialog', { name: '补充识别页码' }));
    fireEvent.click(dialog.getByRole('button', { name: '开始识别' }));
    expect(await dialog.findByRole('alert')).toHaveTextContent('识别服务异常');
    fireEvent.click(dialog.getByRole('button', { name: '关闭补充识别页码' }));
    expect(screen.queryByRole('dialog', { name: '补充识别页码' })).toBeNull();
    expect(trigger).toHaveFocus();

    fireEvent.click(trigger);
    let dialogElement = screen.getByRole('dialog', { name: '补充识别页码' });
    fireEvent(dialogElement, new Event('cancel', { cancelable: true }));
    expect(screen.queryByRole('dialog', { name: '补充识别页码' })).toBeNull();
    expect(trigger).toHaveFocus();

    fireEvent.click(trigger);
    dialogElement = screen.getByRole('dialog', { name: '补充识别页码' });
    fireEvent.mouseDown(dialogElement, { clientX: 5, clientY: 5 });
    fireEvent.click(dialogElement, { clientX: 5, clientY: 5 });
    expect(screen.queryByRole('dialog', { name: '补充识别页码' })).toBeNull();
    expect(trigger).toHaveFocus();
  });

  it('处理中的材料自动刷新，等待当前请求并在失败后降低频率', () => {
    vi.useFakeTimers();
    const onRefresh = vi.fn();
    const updated = [{ ...materials[0], status: 'PROCESSING' }, { ...materials[1], status: 'CREATED' }];
    const props = { ...common, materials: updated, onRefresh };
    const { rerender } = render(<MaterialsView {...props} />);

    vi.advanceTimersByTime(3000);
    expect(onRefresh).toHaveBeenCalledTimes(1);
    rerender(<MaterialsView {...props} loading />);
    vi.advanceTimersByTime(10_000);
    expect(onRefresh).toHaveBeenCalledTimes(1);

    rerender(<MaterialsView {...props} loadError="连接中断" />);
    vi.advanceTimersByTime(9000);
    expect(onRefresh).toHaveBeenCalledTimes(1);
    vi.advanceTimersByTime(1000);
    expect(onRefresh).toHaveBeenCalledTimes(2);

    rerender(<MaterialsView {...props} materials={[materials[0], updated[1]]} />);
    vi.advanceTimersByTime(10_000);
    expect(onRefresh).toHaveBeenCalledTimes(2);
  });
});
