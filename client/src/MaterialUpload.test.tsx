import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  completeUpload, createMaterial, deleteMaterial, getAuthConfig, getIlearnSession, getUploadStatus, initUpload,
  listActiveUploads, listIlearnTerms, uploadPart,
} from './api';
import type { Material } from './api';
import { clearLocalVideos, getLocalVideoUrl } from './lib/localVideoCache';
import MaterialUpload from './MaterialUpload';

vi.mock('./api', async (importOriginal) => ({
  ...await importOriginal<typeof import('./api')>(),
  completeUpload: vi.fn(),
  createMaterial: vi.fn(),
  deleteMaterial: vi.fn(),
  getAuthConfig: vi.fn(),
  getIlearnSession: vi.fn(),
  getUploadStatus: vi.fn(),
  importVideoFromUrl: vi.fn(),
  initUpload: vi.fn(),
  listActiveUploads: vi.fn(),
  listIlearnTerms: vi.fn(),
  uploadPart: vi.fn(),
}));

const pendingUploadsKey = 'sujistudy.pendingUploads';
const partSize = 5 * 1024 * 1024;

describe('材料上传', () => {
  beforeEach(() => {
    let materialId = 0;
    vi.mocked(getAuthConfig).mockResolvedValue({
      deployMode: 'cloud', registrationMode: 'jlu-email', allowedEmailDomains: [], accountManagementEnabled: true,
    });
    vi.mocked(createMaterial).mockImplementation(async (materialType, title) => ({
      id: ++materialId, materialType, title, status: 'CREATED',
    }));
    vi.mocked(initUpload).mockImplementation(async (id, totalParts) => ({ uploadId: `upload-${id}`, totalParts }));
    vi.mocked(uploadPart).mockImplementation(async (_uploadId, partNo) => ({ partNo, received: true }));
    vi.mocked(completeUpload).mockResolvedValue({ objectKey: 'object' });
    vi.mocked(listActiveUploads).mockResolvedValue([]);
  });

  afterEach(() => {
    clearLocalVideos();
    localStorage.removeItem(pendingUploadsKey);
    vi.resetAllMocks();
  });

  it('接收拖放与多选文件，并分别保存类型及标题修改', async () => {
    const onUploaded = vi.fn();
    render(<MaterialUpload onUploaded={onUploaded} />);

    const dropzone = screen.getByRole('heading', { name: '拖入文件即可上传' }).closest<HTMLElement>('.upload-dropzone')!;
    const supportedFormats = '支持多选视频、PDF、DOCX、PPT、Markdown、TXT、图片及包含 Markdown（.md）文件的 ZIP 压缩包。';
    expect(within(dropzone).getByText(supportedFormats)).toBeVisible();
    expect(within(dropzone).getByRole('button', { name: '选择文件' })).toHaveAccessibleDescription(supportedFormats);
    fireEvent.drop(dropzone, {
      dataTransfer: { files: [new File(['pdf'], '课程.PDF')], types: ['Files'] },
    });
    fireEvent.change(screen.getByLabelText('选择文件'), {
      target: { files: [new File(['ppt'], '课件.pptx'), new File(['mp4'], '录像.mp4')] },
    });

    const [lecture, slides, video] = screen.getAllByRole('listitem');
    expect(within(lecture).getByRole('button', { name: '材料类型' })).toHaveTextContent('讲义');
    expect(within(slides).getByRole('button', { name: '材料类型' })).toHaveTextContent('课件');
    expect(within(video).getByRole('button', { name: '材料类型' })).toHaveTextContent('视频');
    fireEvent.click(within(lecture).getByRole('button', { name: '材料类型' }));
    fireEvent.click(within(lecture).getByRole('option', { name: '真题' }));
    fireEvent.change(within(lecture).getByLabelText('标题'), { target: { value: '期末真题' } });
    fireEvent.click(screen.getByRole('button', { name: '上传 3 个文件' }));

    await waitFor(() => expect(onUploaded).toHaveBeenCalledTimes(3));
    expect(createMaterial).toHaveBeenNthCalledWith(1, 'PAST_EXAM', '期末真题');
    expect(createMaterial).toHaveBeenNthCalledWith(2, 'SLIDE', '课件.pptx');
    expect(createMaterial).toHaveBeenNthCalledWith(3, 'VIDEO', '录像.mp4');
    expect(completeUpload).toHaveBeenNthCalledWith(1, 'upload-1');
    expect(completeUpload).toHaveBeenNthCalledWith(2, 'upload-2');
    expect(completeUpload).toHaveBeenNthCalledWith(3, 'upload-3');
  });

  it('识别文本、压缩包和图片文件，并让用户核对和修改默认类型', () => {
    render(<MaterialUpload />);

    fireEvent.change(screen.getByLabelText('选择文件'), {
      target: { files: [
        new File(['md'], '复习笔记.md'),
        new File(['zip'], '历年试卷.ZIP'),
        new File(['jpg'], '第一章练习.jpg'),
        new File(['unknown'], '材料.unknown'),
      ] },
    });

    const [notes, archive, image, unknown] = screen.getAllByRole('listitem');
    expect(within(notes).getByRole('button', { name: '材料类型' })).toHaveTextContent('讲义');
    expect(within(archive).getByRole('button', { name: '材料类型' })).toHaveTextContent('真题');
    expect(within(image).getByRole('button', { name: '材料类型' })).toHaveTextContent('习题与测验');
    expect(within(unknown).getByRole('button', { name: '材料类型' })).toHaveTextContent('讲义');
    expect(within(unknown).getByText(/请核对.*可切换/)).toBeVisible();
    fireEvent.click(within(unknown).getByRole('button', { name: '材料类型' }));
    fireEvent.click(within(unknown).getByRole('option', { name: '课件' }));
    expect(within(unknown).getByRole('button', { name: '材料类型' })).toHaveTextContent('课件');
  });

  it('一个文件分片失败时继续上传其余文件，随后从原会话续传', async () => {
    vi.mocked(uploadPart).mockImplementation(async (uploadId, partNo) => {
      if (uploadId === 'upload-1' && partNo === 2) throw new Error('连接中断');
      return { partNo, received: true };
    });
    const onUploaded = vi.fn();
    const files = [new File([new Uint8Array(5 * 1024 * 1024 + 1)], '第一份.pdf'), new File(['pdf'], '第二份.pdf')];
    render(<MaterialUpload onUploaded={onUploaded} />);
    fireEvent.change(screen.getByLabelText('选择文件'), { target: { files } });
    fireEvent.click(screen.getByRole('button', { name: '上传 2 个文件' }));

    await waitFor(() => expect(onUploaded).toHaveBeenCalledWith(expect.objectContaining({ id: 2 })));
    expect(screen.getByRole('alert')).toHaveTextContent('第 2 个分片上传失败：连接中断');
    expect(completeUpload).not.toHaveBeenCalledWith('upload-1');

    vi.mocked(uploadPart).mockImplementation(async (_uploadId, partNo) => ({ partNo, received: true }));
    vi.mocked(getUploadStatus).mockResolvedValue({
      uploadId: 'upload-1', materialId: 1, totalParts: 2, doneParts: 1, status: 'INIT', uploadedParts: [1],
    });
    const resume = screen.getByRole('button', { name: '继续上传：第一份.pdf' });
    await waitFor(() => expect(resume).toBeEnabled());
    fireEvent.click(resume);

    await waitFor(() => expect(onUploaded).toHaveBeenCalledWith(expect.objectContaining({ id: 1 })));
    expect(createMaterial).toHaveBeenCalledTimes(2);
    expect(initUpload).toHaveBeenCalledTimes(2);
    expect(vi.mocked(uploadPart).mock.calls.filter(([id]) => id === 'upload-1').map(([, number]) => number))
      .toEqual([1, 2, 2]);
  });

  it('仅在传输时拦截刷新，并在完成前只保存用户与上传元数据', async () => {
    let finishPart!: () => void;
    vi.mocked(uploadPart).mockImplementationOnce((_uploadId, partNo) => new Promise((resolve) => {
      finishPart = () => resolve({ partNo, received: true });
    }));
    const onUploaded = vi.fn();
    render(<MaterialUpload userId={7} onUploaded={onUploaded} />);
    const beforeUnload = () => window.dispatchEvent(new Event('beforeunload', { cancelable: true }));
    expect(beforeUnload()).toBe(true);

    fireEvent.change(screen.getByLabelText('选择文件'), { target: { files: [new File(['md'], '笔记.md')] } });
    expect(beforeUnload()).toBe(true);
    fireEvent.click(screen.getByRole('button', { name: '上传 1 个文件' }));

    await waitFor(() => expect(uploadPart).toHaveBeenCalledOnce());
    expect(beforeUnload()).toBe(false);
    expect(JSON.parse(localStorage.getItem(pendingUploadsKey)!)).toEqual([{
      userId: 7, materialId: 1, uploadId: 'upload-1', filename: '笔记.md', title: '笔记.md',
      type: 'LECTURE_PDF', totalParts: 1, fileSize: 2,
    }]);

    finishPart();
    await waitFor(() => expect(onUploaded).toHaveBeenCalledOnce());
    expect(beforeUnload()).toBe(true);
    expect(localStorage.getItem(pendingUploadsKey)).toBeNull();
  });

  it('刷新后恢复当前用户的中断任务，校验原文件并只补传最新状态中的缺片', async () => {
    const file = new File([new Uint8Array(2 * partSize + 1)], '课堂录像.mp4');
    const saved = {
      userId: 7, materialId: 13, uploadId: 'interrupted', filename: file.name, title: '计网录像',
      type: 'VIDEO', totalParts: 3, fileSize: file.size,
    };
    const otherUser = { ...saved, userId: 8, materialId: 14, uploadId: 'other-user', filename: '其他账户录像.mp4' };
    localStorage.setItem(pendingUploadsKey, JSON.stringify([saved, otherUser]));
    vi.mocked(listActiveUploads).mockResolvedValue([{
      uploadId: saved.uploadId, materialId: saved.materialId, materialTitle: saved.title, materialType: 'VIDEO',
      totalParts: 3, doneParts: 1, uploadedParts: [1], createdAt: '2026-12-03T10:00:00',
    }]);
    vi.mocked(getUploadStatus).mockResolvedValue({
      uploadId: saved.uploadId, materialId: saved.materialId, totalParts: 3, doneParts: 2,
      uploadedParts: [1, 3], status: 'INIT',
    });
    const onUploaded = vi.fn();

    render(<MaterialUpload userId={7} onUploaded={onUploaded} />);

    expect(await screen.findByText(/已上传 1／3 片/)).toBeVisible();
    expect(screen.getByText(file.name)).toBeVisible();
    expect(screen.queryByText(otherUser.filename)).not.toBeInTheDocument();
    const input = screen.getByLabelText(`原文件：${file.name}`);
    fireEvent.change(input, { target: { files: [new File(['wrong size'], file.name)] } });
    expect(screen.getByRole('alert')).toHaveTextContent('文件大小');
    expect(uploadPart).not.toHaveBeenCalled();
    fireEvent.change(input, { target: { files: [file] } });

    await waitFor(() => expect(onUploaded).toHaveBeenCalledWith(expect.objectContaining({ id: saved.materialId })));
    expect(getUploadStatus).toHaveBeenCalledWith(saved.uploadId, expect.any(AbortSignal));
    expect(uploadPart).toHaveBeenCalledOnce();
    expect(uploadPart).toHaveBeenCalledWith(saved.uploadId, 2, expect.objectContaining({ size: partSize }));
    expect(completeUpload).toHaveBeenCalledWith(saved.uploadId);
    expect(createMaterial).not.toHaveBeenCalled();
    expect(initUpload).not.toHaveBeenCalled();
    expect(JSON.parse(localStorage.getItem(pendingUploadsKey)!)).toEqual([otherUser]);
  });

  it('恢复没有浏览器记录的中断任务，并可放弃后删除材料', async () => {
    const item = {
      uploadId: 'server-only', materialId: 17, materialTitle: '章节练习', materialType: 'QUIZ' as const,
      totalParts: 2, doneParts: 1, uploadedParts: [1], createdAt: '2026-12-03T10:00:00',
    };
    vi.mocked(listActiveUploads).mockResolvedValue([item]);
    vi.mocked(deleteMaterial).mockResolvedValue();
    const onMaterialDeleted = vi.fn();

    render(<MaterialUpload userId={7} onMaterialDeleted={onMaterialDeleted} />);
    expect(await screen.findByText('章节练习')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '放弃并清理' }));

    await waitFor(() => expect(onMaterialDeleted).toHaveBeenCalledWith(item.materialId));
    expect(deleteMaterial).toHaveBeenCalledWith(item.materialId);
    expect(screen.queryByText('章节练习')).not.toBeInTheDocument();
  });

  it('右侧材料库删除未完成材料后同步清理中断任务卡片与本地记录', async () => {
    const saved = {
      userId: 7, materialId: 19, uploadId: 'deleted-from-library', filename: '未完成讲义.pdf', title: '未完成讲义',
      type: 'LECTURE_PDF', totalParts: 2, fileSize: 1024,
    };
    localStorage.setItem(pendingUploadsKey, JSON.stringify([saved]));
    vi.mocked(listActiveUploads).mockResolvedValue([{
      uploadId: saved.uploadId, materialId: saved.materialId, materialTitle: saved.title, materialType: 'LECTURE_PDF',
      totalParts: 2, doneParts: 1, uploadedParts: [1], createdAt: '2026-12-03T10:00:00',
    }]);
    const createdMaterial: Material = { id: 19, title: '未完成讲义', materialType: 'LECTURE_PDF', status: 'CREATED' };
    const { rerender } = render(<MaterialUpload userId={7} materials={[createdMaterial]} materialsLoaded />);
    expect(await screen.findByText('未完成讲义')).toBeVisible();

    rerender(<MaterialUpload userId={7} materials={[]} materialsLoaded isMaterialDeleted={(id) => id === 19} />);
    await waitFor(() => expect(screen.queryByText('未完成讲义')).not.toBeInTheDocument());
    expect(localStorage.getItem(pendingUploadsKey)).toBeNull();
  });

  it('逐一跟踪每份已上传材料的预处理阶段', async () => {
    const onUploaded = vi.fn();
    const { rerender } = render(<MaterialUpload onUploaded={onUploaded} />);
    fireEvent.change(screen.getByLabelText('选择文件'), {
      target: { files: [new File(['mp4'], '录像.mp4'), new File(['pdf'], '笔记.pdf')] },
    });
    fireEvent.click(screen.getByRole('button', { name: '上传 2 个文件' }));
    await waitFor(() => expect(onUploaded).toHaveBeenCalledTimes(2));

    rerender(<MaterialUpload onUploaded={onUploaded} materials={[
      { id: 1, title: '录像.mp4', materialType: 'VIDEO', status: 'PROCESSING', preprocessStage: 'FRAMES' },
      { id: 2, title: '笔记.pdf', materialType: 'LECTURE_PDF', status: 'READY' },
    ]} />);

    const [video, lecture] = screen.getAllByRole('listitem');
    expect(within(video).getByRole('status')).toHaveTextContent('抽帧识别中');
    expect(within(lecture).getByRole('status')).toHaveTextContent('预处理完成');
  });

  it('local 模式展示学在吉大导入区块与直链导入折叠区，并同步连接状态', async () => {
    vi.mocked(getAuthConfig).mockResolvedValue({
      deployMode: 'local', registrationMode: 'open', allowedEmailDomains: [], accountManagementEnabled: true,
    });
    vi.mocked(getIlearnSession).mockResolvedValue({
      connected: true,
      studentName: '李明',
      studentNo: '20220009',
      schoolName: '软件学院',
      updatedAt: '2026-12-02T10:00:00',
    });
    vi.mocked(listIlearnTerms).mockResolvedValue([]);

    render(<MaterialUpload />);

    expect(await screen.findByRole('heading', { name: '从学在吉大导入' })).toBeVisible();
    expect(await screen.findByText('已连接 · 李明')).toBeVisible();
    expect(screen.getByText('通过视频链接直接导入').closest('details')).not.toHaveAttribute('open');

    fireEvent.click(screen.getByRole('button', { name: '打开学在吉大导入' }));
    expect(screen.getByRole('dialog', { name: '学在吉大选课导入' })).toBeVisible();
  });

  it('local 模式未连接时展示未连接状态，cloud 模式隐藏两项导入入口', async () => {
    vi.mocked(getAuthConfig).mockResolvedValue({
      deployMode: 'local', registrationMode: 'open', allowedEmailDomains: [], accountManagementEnabled: true,
    });
    vi.mocked(getIlearnSession).mockResolvedValue({
      connected: false,
      studentName: null,
      studentNo: null,
      schoolName: null,
      updatedAt: null,
    });

    const { unmount } = render(<MaterialUpload />);
    expect(await screen.findByText('未连接')).toBeVisible();
    unmount();

    vi.mocked(getIlearnSession).mockClear();
    vi.mocked(getAuthConfig).mockResolvedValue({
      deployMode: 'cloud', registrationMode: 'jlu-email', allowedEmailDomains: [], accountManagementEnabled: true,
    });

    render(<MaterialUpload />);
    await waitFor(() => expect(getAuthConfig).toHaveBeenCalledTimes(2));
    expect(getIlearnSession).not.toHaveBeenCalled();
    expect(screen.queryByRole('heading', { name: '从学在吉大导入' })).toBeNull();
    expect(screen.queryByText('通过视频链接直接导入')).toBeNull();
  });

  it('视频上传合并完成后为原生 MP4 注册会话级本地 ObjectURL，跳过文档与非原生格式', async () => {
    const originalCreate = URL.createObjectURL;
    const originalRevoke = URL.revokeObjectURL;
    let seq = 0;
    Object.defineProperty(URL, 'createObjectURL', {
      configurable: true,
      writable: true,
      value: vi.fn(() => `blob:upload-${++seq}`),
    });
    Object.defineProperty(URL, 'revokeObjectURL', {
      configurable: true,
      writable: true,
      value: vi.fn(),
    });
    try {
      const onUploaded = vi.fn();
      render(<MaterialUpload onUploaded={onUploaded} />);
      fireEvent.change(screen.getByLabelText('选择文件'), {
        target: {
          files: [
            new File(['mp4'], '课堂.mp4', { type: 'video/mp4' }),
            new File(['mkv'], '录屏.mkv', { type: 'video/x-matroska' }),
            new File(['pdf'], '讲义.pdf', { type: 'application/pdf' }),
          ],
        },
      });
      fireEvent.click(screen.getByRole('button', { name: '上传 3 个文件' }));

      await waitFor(() => expect(onUploaded).toHaveBeenCalledTimes(3));
      expect(getLocalVideoUrl(1)).toBe('blob:upload-1');
      expect(getLocalVideoUrl(2)).toBeNull();
      expect(getLocalVideoUrl(3)).toBeNull();
    } finally {
      clearLocalVideos();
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
