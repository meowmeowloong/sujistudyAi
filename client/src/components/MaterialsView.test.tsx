import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { deleteMaterial, getMaterial, listQuestions, prepareMaterial } from '../api';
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
}));

const materials: Material[] = [
  { id: 1, title: '操作系统 第一章', materialType: 'LECTURE_PDF', status: 'READY' },
  { id: 2, title: '操作系统 第二章', materialType: 'LECTURE_PDF', status: 'READY' },
  { id: 3, title: '操作系统 第三章', materialType: 'LECTURE_PDF', status: 'FAILED', preprocessError: '文档解析失败' },
  { id: 4, title: '操作系统 课堂录像', materialType: 'VIDEO', status: 'READY' },
];

const common = {
  userId: 7, materials, loading: false, loadError: '', busy: false, history: null, generation: null,
  onGenerate: vi.fn(), onRefresh: vi.fn(), onOpenSummary: vi.fn(), onMaterialDeleted: vi.fn(), active: true,
  isMaterialDeleted: () => false,
};

function group(name: string) {
  return screen.getByRole('button', { name: new RegExp(`^${name} `) });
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

  it('首次请求的材料分组默认折叠，显示计数并支持按组和全部展开收起', () => {
    const { rerender } = render(<MaterialsView {...common} materials={[]} loading />);
    rerender(<MaterialsView {...common} />);
    const lecture = group('讲义与笔记');
    const video = group('视频');
    expect(lecture).toHaveTextContent(/3 份.*就绪 2.*失败 1.*已选 0/);
    expect(lecture).toHaveAttribute('aria-expanded', 'false');
    expect(video).toHaveAttribute('aria-expanded', 'false');
    expect(screen.queryByRole('checkbox')).not.toBeInTheDocument();

    fireEvent.click(lecture);
    expect(lecture).toHaveAttribute('aria-expanded', 'true');
    fireEvent.click(screen.getByRole('checkbox', { name: '操作系统 第一章' }));
    expect(lecture).toHaveTextContent('已选 1');
    fireEvent.click(lecture);
    expect(lecture).toHaveAttribute('aria-expanded', 'false');
    fireEvent.click(screen.getByRole('button', { name: '展开全部' }));
    expect(lecture).toHaveAttribute('aria-expanded', 'true');
    expect(video).toHaveAttribute('aria-expanded', 'true');
    fireEvent.click(screen.getByRole('button', { name: '收起全部' }));
    expect(lecture).toHaveAttribute('aria-expanded', 'false');
    expect(video).toHaveAttribute('aria-expanded', 'false');
    expect(screen.getByText('已选 1 份材料')).toBeVisible();
  });

  it('按关键词显示材料，按组全选当前结果并保留已经选中的材料', () => {
    const onGenerate = vi.fn();
    render(<MaterialsView {...common} onGenerate={onGenerate} />);

    fireEvent.click(group('讲义与笔记'));
    fireEvent.click(screen.getByRole('checkbox', { name: '操作系统 第一章' }));
    fireEvent.change(screen.getByRole('searchbox', { name: '搜索材料' }), { target: { value: '第二章' } });
    expect(screen.queryByRole('checkbox', { name: '操作系统 第一章' })).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: '全选本组：讲义与笔记' }));
    fireEvent.click(screen.getByRole('button', { name: '生成复习笔记' }));
    expect(onGenerate).toHaveBeenLastCalledWith([1, 2]);

    fireEvent.click(screen.getByRole('button', { name: '取消全选：讲义与笔记' }));
    fireEvent.click(screen.getByRole('button', { name: '生成复习笔记' }));
    expect(onGenerate).toHaveBeenLastCalledWith([1]);
  });

  it('待续传材料显示未完成上传且不可选为笔记来源', () => {
    render(<MaterialsView {...common} materials={[
      { id: 6, title: '章节讲义', materialType: 'LECTURE_PDF', status: 'CREATED' },
    ]} />);
    fireEvent.click(group('讲义与笔记'));

    expect(screen.getByText('未完成上传')).toBeVisible();
    expect(screen.getByRole('checkbox', { name: '章节讲义' })).toBeDisabled();
  });

  it('搜索和失败筛选展开命中的分组，就绪筛选只显示就绪项目', () => {
    render(<MaterialsView {...common} />);
    fireEvent.change(screen.getByRole('searchbox', { name: '搜索材料' }), { target: { value: '录像' } });
    expect(group('视频')).toHaveAttribute('aria-expanded', 'true');
    expect(screen.getByRole('checkbox', { name: '操作系统 课堂录像' })).toBeEnabled();
    expect(screen.queryByRole('button', { name: /^讲义与笔记 / })).toBeNull();

    fireEvent.change(screen.getByRole('searchbox', { name: '搜索材料' }), { target: { value: '' } });
    fireEvent.change(screen.getByRole('combobox', { name: '材料状态' }), { target: { value: 'FAILED' } });
    expect(group('讲义与笔记')).toHaveAttribute('aria-expanded', 'true');
    expect(screen.getByRole('checkbox', { name: '操作系统 第三章' })).toBeDisabled();
    expect(screen.queryByRole('checkbox', { name: '操作系统 第一章' })).toBeNull();
    fireEvent.change(screen.getByRole('combobox', { name: '材料状态' }), { target: { value: 'READY' } });
    expect(screen.getByRole('checkbox', { name: '操作系统 第一章' })).toBeEnabled();
    expect(screen.queryByRole('checkbox', { name: '操作系统 第三章' })).toBeNull();
  });

  it('自动展开上传回执和后来入列的类型，保留材料轮询后的选中状态', () => {
    const { rerender } = render(<MaterialsView {...common} />);
    fireEvent.click(group('讲义与笔记'));
    fireEvent.click(screen.getByRole('checkbox', { name: '操作系统 第一章' }));
    fireEvent.click(group('讲义与笔记'));
    fireEvent.click(screen.getByRole('button', { name: '完成上传' }));
    expect(group('课件')).toHaveAttribute('aria-expanded', 'true');
    expect(screen.getByRole('checkbox', { name: uploaded.title })).toBeDisabled();
    fireEvent.click(group('课件'));

    const processing = { ...materials[0], status: 'PROCESSING' };
    const readyUpload = { ...uploaded, status: 'READY' };
    const addedToList: Material = { id: 6, title: '新课堂录像', materialType: 'VIDEO', status: 'FAILED' };
    rerender(<MaterialsView {...common} materials={[processing, ...materials.slice(1), readyUpload, addedToList]} />);
    expect(group('视频')).toHaveAttribute('aria-expanded', 'true');
    expect(group('课件')).toHaveAttribute('aria-expanded', 'false');
    expect(group('讲义与笔记')).toHaveAttribute('aria-expanded', 'false');
    expect(screen.getByText('已选 0 份材料')).toBeVisible();
    rerender(<MaterialsView {...common} materials={[...materials, readyUpload, addedToList]} />);
    expect(screen.getByText('已选 1 份材料')).toBeVisible();
  });

  it('可取消单条删除，也可确认后移除材料、选中项与已打开的例题', async () => {
    vi.mocked(listQuestions).mockResolvedValue([
      { id: 1, questionNo: '1', stem: '课程例题内容', optionsJson: null, answer: null, section: null },
    ]);
    let resolveDelete!: () => void;
    vi.mocked(deleteMaterial).mockImplementation(() => new Promise<void>((resolve) => { resolveDelete = resolve; }));
    renderWithDelete(materials);
    fireEvent.click(group('讲义与笔记'));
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
    fireEvent.click(screen.getByRole('button', { name: '清理失败（2）' }));
    const dialog = within(screen.getByRole('alertdialog', { name: '清理失败材料' }));
    expect(dialog.getByText(/2 份/)).toBeVisible();
    fireEvent.click(dialog.getByRole('button', { name: '确认删除' }));
    await waitFor(() => expect(vi.mocked(deleteMaterial).mock.calls).toEqual([[3], [4]]));
    expect(screen.queryByRole('checkbox', { name: '操作系统 第三章' })).toBeNull();
    await act(async () => { rejectVideo(new Error('网络异常')); });

    expect(screen.getByText('已删除 1 份材料，1 份删除失败。')).toBeVisible();
    expect(screen.getByRole('button', { name: '清理失败（1）' })).toBeEnabled();
    fireEvent.change(screen.getByRole('searchbox', { name: '搜索材料' }), { target: { value: '录像' } });
    expect(screen.getByRole('checkbox', { name: '操作系统 课堂录像' })).toBeVisible();
  });

  it('删除后忽略同一材料晚到的上传回执', async () => {
    vi.mocked(deleteMaterial).mockResolvedValue(undefined);
    renderWithDelete([{ ...uploaded, status: 'CREATED' }]);
    fireEvent.click(group('课件'));
    fireEvent.click(screen.getByRole('button', { name: `删除：${uploaded.title}` }));
    fireEvent.click(within(screen.getByRole('alertdialog')).getByRole('button', { name: '确认删除' }));
    expect(await screen.findByText('已删除材料。')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '完成上传' }));
    expect(screen.queryByRole('button', { name: /^课件 / })).toBeNull();
    expect(common.onRefresh).not.toHaveBeenCalled();
  });

  it('先读取失败材料的最新状态，再提交重试并刷新列表', async () => {
    vi.mocked(getMaterial).mockResolvedValue(materials[2]);
    vi.mocked(prepareMaterial).mockResolvedValue({ ...materials[2], status: 'PROCESSING', preprocessError: null });
    const onRefresh = vi.fn();
    render(<MaterialsView {...common} onRefresh={onRefresh} />);
    fireEvent.click(group('讲义与笔记'));
    expect(screen.getByRole('checkbox', { name: '操作系统 第三章' })).toBeDisabled();
    fireEvent.click(screen.getByRole('button', { name: '重试预处理：操作系统 第三章' }));

    await waitFor(() => expect(onRefresh).toHaveBeenCalled());
    expect(getMaterial).toHaveBeenCalledWith(3, expect.any(AbortSignal));
    expect(prepareMaterial).toHaveBeenCalledWith(3);
    expect(screen.queryByRole('button', { name: '重试预处理：操作系统 第三章' })).not.toBeInTheDocument();
    expect(screen.getByText('正在排队')).toBeInTheDocument();
  });

  it('重试时发现材料已经可用，直接更新材料状态', async () => {
    vi.mocked(getMaterial).mockResolvedValue({ ...materials[2], status: 'READY', preprocessError: null });
    const onRefresh = vi.fn();
    render(<MaterialsView {...common} onRefresh={onRefresh} />);
    fireEvent.click(group('讲义与笔记'));
    fireEvent.click(screen.getByRole('button', { name: '重试预处理：操作系统 第三章' }));

    await waitFor(() => expect(screen.getByRole('checkbox', { name: '操作系统 第三章' })).toBeEnabled());
    expect(prepareMaterial).not.toHaveBeenCalled();
    expect(onRefresh).toHaveBeenCalled();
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
