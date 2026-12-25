import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  ApiError, completeUpload, createMaterial, deleteMaterial, getAuthConfig, getIlearnSession, getMaterial, getUploadStatus,
  importLocalFilePath, importLocalVideoPath, initUpload, listActiveUploads, listIlearnTerms, presignUploadPart,
  putPresignedPart, uploadPart,
} from './api';
import type { Material, PresignedUploadPart } from './api';
import { clearLocalVideos, getLocalVideoUrl } from './lib/localVideoCache';
import MaterialUpload from './MaterialUpload';

vi.mock('./api', async (importOriginal) => ({
  ...await importOriginal<typeof import('./api')>(),
  completeUpload: vi.fn(),
  createMaterial: vi.fn(),
  deleteMaterial: vi.fn(),
  getAuthConfig: vi.fn(),
  getIlearnSession: vi.fn(),
  getMaterial: vi.fn(),
  getUploadStatus: vi.fn(),
  importLocalFilePath: vi.fn(),
  importLocalVideoPath: vi.fn(),
  importVideoFromUrl: vi.fn(),
  initUpload: vi.fn(),
  listActiveUploads: vi.fn(),
  listIlearnTerms: vi.fn(),
  presignUploadPart: vi.fn(),
  putPresignedPart: vi.fn(),
  uploadPart: vi.fn(),
}));

const pendingUploadsKey = 'sujistudy.pendingUploads';
const partSize = 5 * 1024 * 1024;

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason: unknown) => void;
  const promise = new Promise<T>((onResolve, onReject) => {
    resolve = onResolve;
    reject = onReject;
  });
  return { promise, resolve, reject };
}

function presignedPart(partNo: number, uploadId = 'upload-1'): PresignedUploadPart {
  return { url: `https://minio.example/${uploadId}/part-${partNo}`, expiresInSeconds: 300, partNo };
}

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
    vi.mocked(presignUploadPart).mockRejectedValue(
      new ApiError('未开启 MinIO 预签名直传', 501, 'UPLOAD_PRESIGN_UNSUPPORTED'),
    );
    vi.mocked(putPresignedPart).mockResolvedValue();
    vi.mocked(importLocalVideoPath).mockImplementation(async (path, title) => ({
      id: 900,
      title: title || path.split(/[\\/]/).pop() || '本地视频',
      materialType: 'VIDEO',
      status: 'CREATED',
    }));
  });

  afterEach(() => {
    clearLocalVideos();
    localStorage.removeItem(pendingUploadsKey);
    delete window.sujistudyDesktop;
    vi.resetAllMocks();
  });

  it('分类型卡片接收拖放与多选文件，默认类型可核对并快速切换真题与小测', async () => {
    const onUploaded = vi.fn();
    render(<MaterialUpload onUploaded={onUploaded} />);

    const mainCard = screen.getByRole('heading', { name: '上传试卷 / 小测' }).closest<HTMLElement>('.upload-card')!;
    expect(screen.getByText('可拖入或选择多份文件')).toBeVisible();
    expect(screen.getByText('习题与课后练习')).toBeVisible();
    expect(screen.getByText('PDF、PPT、Markdown 或笔记')).toBeVisible();
    expect(screen.getByText('课程录屏视频')).toBeVisible();
    expect(screen.queryByText(/可选 ·/)).toBeNull();
    expect(screen.queryByText(/支持多选视频、PDF/)).toBeNull();
    expect(screen.queryByText(/不限制视频时长与识别页数/)).toBeNull();
    expect(screen.queryByText(/通过云端体验转发服务器/)).toBeNull();
    expect(within(mainCard).getByRole('button', { name: '选择文件' })).toBeVisible();
    fireEvent.dragEnter(mainCard, { dataTransfer: { types: ['Files'] } });
    expect(mainCard).toHaveClass('is-dragging');
    fireEvent.drop(mainCard, {
      dataTransfer: { files: [new File(['pdf'], '课程.PDF')], types: ['Files'] },
    });
    expect(mainCard).not.toHaveClass('is-dragging');
    fireEvent.change(screen.getByLabelText('选择作业题文件'), {
      target: { files: [new File(['doc'], '作业.docx')] },
    });
    fireEvent.change(screen.getByLabelText('选择讲义或课件文件'), {
      target: { files: [new File(['ppt'], '课件.pptx')] },
    });
    fireEvent.change(screen.getByLabelText('选择课程录像文件'), {
      target: { files: [new File(['mp4'], '录像.mp4')] },
    });

    const [exam, assignment, slides, video] = screen.getAllByRole('listitem');
    expect(within(exam).getByRole('button', { name: '材料类型' })).toHaveTextContent('真题');
    expect(within(assignment).getByRole('button', { name: '材料类型' })).toHaveTextContent('作业');
    expect(within(slides).getByRole('button', { name: '材料类型' })).toHaveTextContent('课件');
    expect(within(video).getByRole('button', { name: '材料类型' })).toHaveTextContent('视频');

    const quickSwitch = within(exam).getByRole('group', { name: '快速切换真题或小测：课程.PDF' });
    expect(within(quickSwitch).getByRole('button', { name: '真题' })).toHaveAttribute('aria-pressed', 'true');
    fireEvent.click(within(quickSwitch).getByRole('button', { name: '小测' }));
    expect(within(exam).getByRole('button', { name: '材料类型' })).toHaveTextContent('习题与测验');
    expect(within(quickSwitch).getByRole('button', { name: '小测' })).toHaveAttribute('aria-pressed', 'true');
    fireEvent.click(within(exam).getByRole('button', { name: '材料类型' }));
    fireEvent.click(within(exam).getByRole('option', { name: '讲义与笔记' }));
    expect(within(exam).getByRole('group', { name: '快速切换真题或小测：课程.PDF' })).toBeVisible();
    fireEvent.click(within(exam).getByRole('button', { name: '小测' }));
    fireEvent.change(within(exam).getByLabelText('标题'), { target: { value: '期末真题' } });
    fireEvent.click(screen.getByRole('button', { name: '上传 4 个文件' }));

    await waitFor(() => expect(onUploaded).toHaveBeenCalledTimes(4));
    expect(createMaterial).toHaveBeenNthCalledWith(1, 'QUIZ', '期末真题');
    expect(createMaterial).toHaveBeenNthCalledWith(2, 'ASSIGNMENT', '作业.docx');
    expect(createMaterial).toHaveBeenNthCalledWith(3, 'SLIDE', '课件.pptx');
    expect(createMaterial).toHaveBeenNthCalledWith(4, 'VIDEO', '录像.mp4');
    expect(completeUpload).toHaveBeenNthCalledWith(1, 'upload-1');
    expect(completeUpload).toHaveBeenNthCalledWith(2, 'upload-2');
    expect(completeUpload).toHaveBeenNthCalledWith(3, 'upload-3');
    expect(completeUpload).toHaveBeenNthCalledWith(4, 'upload-4');
  });

  it('识别文本、压缩包和图片文件，并让用户核对和修改默认类型', () => {
    render(<MaterialUpload />);

    fireEvent.change(screen.getByLabelText('选择讲义或课件文件'), {
      target: { files: [
        new File(['md'], '复习笔记.md'),
        new File(['zip'], '历年试卷.ZIP'),
        new File(['jpg'], '第一章练习.jpg'),
        new File(['unknown'], '材料.unknown'),
      ] },
    });

    const [notes, archive, image, unknown] = screen.getAllByRole('listitem');
    expect(within(notes).getByRole('button', { name: '材料类型' })).toHaveTextContent('讲义与笔记');
    expect(within(archive).getByRole('button', { name: '材料类型' })).toHaveTextContent('真题');
    expect(within(image).getByRole('button', { name: '材料类型' })).toHaveTextContent('习题与测验');
    expect(within(unknown).getByRole('button', { name: '材料类型' })).toHaveTextContent('讲义与笔记');
    expect(within(unknown).getByText(/请核对.*可切换/)).toBeVisible();
    fireEvent.click(within(unknown).getByRole('button', { name: '材料类型' }));
    fireEvent.click(within(unknown).getByRole('option', { name: '课件' }));
    expect(within(unknown).getByRole('button', { name: '材料类型' })).toHaveTextContent('课件');
  });

  it('PDF 文档条目可填写识别页码范围，填写后随建档提交，留空只传两参', async () => {
    const onUploaded = vi.fn();
    render(<MaterialUpload onUploaded={onUploaded} />);
    fireEvent.change(screen.getByLabelText('选择讲义或课件文件'), {
      target: { files: [
        new File(['pdf'], '扫描讲义.pdf'),
        new File(['pdf'], '期末试卷.pdf'),
        new File(['ppt'], '课件.pptx'),
      ] },
    });

    const [lecture, examPdf, slides] = screen.getAllByRole('listitem');
    const pagesInput = within(lecture).getByLabelText('识别页码范围');
    expect(pagesInput).toHaveAttribute('placeholder', '默认全部页码，或填 1-5, 8');
    expect(within(examPdf).getByLabelText('识别页码范围')).toBeInTheDocument();
    expect(within(slides).queryByLabelText('识别页码范围')).toBeNull();
    fireEvent.change(pagesInput, { target: { value: ' 1-5, 8 ' } });
    fireEvent.click(screen.getByRole('button', { name: '上传 3 个文件' }));

    await waitFor(() => expect(onUploaded).toHaveBeenCalledTimes(3));
    expect(vi.mocked(createMaterial).mock.calls[0]).toEqual(['LECTURE_PDF', '扫描讲义.pdf', '1-5, 8']);
    expect(vi.mocked(createMaterial).mock.calls[1]).toEqual(['PAST_EXAM', '期末试卷.pdf']);
    expect(vi.mocked(createMaterial).mock.calls[2]).toEqual(['SLIDE', '课件.pptx']);
  });

  it('一个文件分片失败时继续上传其余文件，随后从原会话续传', async () => {
    vi.mocked(uploadPart).mockImplementation(async (uploadId, partNo) => {
      if (uploadId === 'upload-1' && partNo === 2) throw new Error('连接中断');
      return { partNo, received: true };
    });
    const onUploaded = vi.fn();
    const files = [new File([new Uint8Array(5 * 1024 * 1024 + 1)], '第一份.pdf'), new File(['pdf'], '第二份.pdf')];
    render(<MaterialUpload onUploaded={onUploaded} />);
    fireEvent.change(screen.getByLabelText('选择讲义或课件文件'), { target: { files } });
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

  it('优先请求预签名并携带指纹与大小，直传 MinIO 成功后不再走后端中转', async () => {
    vi.mocked(presignUploadPart).mockImplementation(async (_uploadId, partNo) => ({
      url: `https://minio.example/upload-1/part-${partNo}`,
      expiresInSeconds: 300,
      partNo,
    }));
    const onUploaded = vi.fn();
    render(<MaterialUpload onUploaded={onUploaded} />);
    const file = new File(['hello'], '讲义.pdf');
    fireEvent.change(screen.getByLabelText('选择讲义或课件文件'), { target: { files: [file] } });
    fireEvent.click(screen.getByRole('button', { name: '上传 1 个文件' }));

    await waitFor(() => expect(onUploaded).toHaveBeenCalledOnce());
    expect(initUpload).toHaveBeenCalledWith(1, 1, {
      fileHash: expect.stringMatching(/^[0-9a-f]{64}$/),
      fileSize: 5,
    });
    expect(presignUploadPart).toHaveBeenCalledWith('upload-1', 1, {
      fileHash: expect.stringMatching(/^[0-9a-f]{64}$/),
      fileSize: 5,
      partSize: 5,
    }, expect.any(AbortSignal));
    expect(putPresignedPart).toHaveBeenCalledWith(
      'https://minio.example/upload-1/part-1',
      expect.objectContaining({ size: 5 }),
      expect.any(AbortSignal),
    );
    expect(uploadPart).not.toHaveBeenCalled();
    expect(completeUpload).toHaveBeenCalledWith('upload-1');
  });

  it('预签名直传 PUT 失败时平滑回退到后端分片上传', async () => {
    vi.mocked(presignUploadPart).mockResolvedValue({
      url: 'https://minio.example/upload-1/part-1',
      expiresInSeconds: 300,
      partNo: 1,
    });
    vi.mocked(putPresignedPart).mockRejectedValue(new Error('直传分片到 MinIO 失败（HTTP 403）'));
    const onUploaded = vi.fn();
    render(<MaterialUpload onUploaded={onUploaded} />);
    fireEvent.change(screen.getByLabelText('选择讲义或课件文件'), {
      target: { files: [new File(['fallback'], '课件.pdf')] },
    });
    fireEvent.click(screen.getByRole('button', { name: '上传 1 个文件' }));

    await waitFor(() => expect(onUploaded).toHaveBeenCalledOnce());
    expect(uploadPart).toHaveBeenCalledWith('upload-1', 1, expect.objectContaining({ size: 8 }));
    expect(completeUpload).toHaveBeenCalledWith('upload-1');
  });

  it('重复 ZIP 初始化时复用已有材料并跳过分片上传', async () => {
    const existing: Material = { id: 9, title: '资料.zip', materialType: 'PAST_EXAM', status: 'READY' };
    vi.mocked(initUpload).mockRejectedValueOnce(new ApiError('该材料已上传，无需重复导入', 409, 'DUPLICATE_MATERIAL', 9));
    vi.mocked(getMaterial).mockResolvedValueOnce(existing);
    const onUploaded = vi.fn();
    render(<MaterialUpload onUploaded={onUploaded} />);

    fireEvent.change(screen.getByLabelText('选择试卷或小测文件'), {
      target: { files: [new File(['zip'], '资料.zip')] },
    });
    fireEvent.click(screen.getByRole('button', { name: '上传 1 个文件' }));

    expect(await screen.findByText('已存在相同材料，无需重复上传')).toBeVisible();
    await waitFor(() => expect(onUploaded).toHaveBeenCalledWith(existing));
    expect(deleteMaterial).toHaveBeenCalledWith(1);
    expect(initUpload).toHaveBeenCalledWith(1, 1, {
      fileHash: expect.stringMatching(/^zip-sha256:[0-9a-f]{64}$/),
      fileSize: 3,
    });
    expect(uploadPart).not.toHaveBeenCalled();
    expect(completeUpload).not.toHaveBeenCalled();
  });

  it('五个分片直传时最多三片同时在飞，全部完成后才请求合并', async () => {
    const releasePuts = deferred<void>();
    let inFlight = 0;
    let peak = 0;
    vi.mocked(presignUploadPart).mockImplementation(async (_uploadId, partNo) => presignedPart(partNo));
    vi.mocked(putPresignedPart).mockImplementation(async () => {
      inFlight += 1;
      peak = Math.max(peak, inFlight);
      try {
        await releasePuts.promise;
      } finally {
        inFlight -= 1;
      }
    });
    const file = new File([new Uint8Array(4 * partSize + 1)], '五片讲义.pdf');
    const onUploaded = vi.fn();
    render(<MaterialUpload onUploaded={onUploaded} />);
    fireEvent.change(screen.getByLabelText('选择讲义或课件文件'), { target: { files: [file] } });
    fireEvent.click(screen.getByRole('button', { name: '上传 1 个文件' }));

    try {
      await waitFor(() => expect(putPresignedPart).toHaveBeenCalledTimes(3));
      expect(inFlight).toBe(3);
      expect(completeUpload).not.toHaveBeenCalled();
    } finally {
      releasePuts.resolve();
    }

    await waitFor(() => expect(onUploaded).toHaveBeenCalledOnce());
    expect(peak).toBeLessThanOrEqual(3);
    expect(inFlight).toBe(0);
    expect(vi.mocked(putPresignedPart).mock.calls.map(([url]) => url).sort())
      .toEqual([1, 2, 3, 4, 5].map((partNo) => presignedPart(partNo).url));
    expect(uploadPart).not.toHaveBeenCalled();
    expect(completeUpload).toHaveBeenCalledOnce();
    expect(completeUpload).toHaveBeenCalledWith('upload-1');
  });

  it('并发直传遇到 409 立即取消在飞请求，并跳过晚到签名及未开始的分片', async () => {
    const conflict = deferred<PresignedUploadPart>();
    const latePresign = deferred<PresignedUploadPart>();
    const releasePut = deferred<void>();
    vi.mocked(presignUploadPart).mockImplementation(async (uploadId, partNo) => {
      if (uploadId === 'upload-1' && partNo === 2) return conflict.promise;
      if (uploadId === 'upload-1' && partNo === 3) return latePresign.promise;
      return presignedPart(partNo, uploadId);
    });
    vi.mocked(putPresignedPart).mockImplementation(async (url) => {
      if (url === presignedPart(1).url) await releasePut.promise;
    });
    const onUploaded = vi.fn();
    const file = new File([new Uint8Array(4 * partSize + 1)], '指纹冲突讲义.pdf');
    const otherFile = new File(['ok'], '另一份讲义.pdf');
    const conflictMessage = '文件指纹或大小与原上传会话不一致，请重新选择原文件或重新上传。';
    render(<MaterialUpload onUploaded={onUploaded} />);
    fireEvent.change(screen.getByLabelText('选择讲义或课件文件'), { target: { files: [file, otherFile] } });
    fireEvent.click(screen.getByRole('button', { name: '上传 2 个文件' }));

    try {
      await waitFor(() => {
        expect(presignUploadPart).toHaveBeenCalledTimes(3);
        expect(putPresignedPart).toHaveBeenCalledOnce();
      });
      const [, , inFlightPut] = vi.mocked(putPresignedPart).mock.calls[0];
      const [, , , inFlightPresign] = vi.mocked(presignUploadPart).mock.calls[2];
      expect(inFlightPut?.aborted).toBe(false);
      expect(inFlightPresign?.aborted).toBe(false);
      conflict.reject(new ApiError(conflictMessage, 409, 'UPLOAD_FINGERPRINT_MISMATCH'));

      await waitFor(() => {
        expect(inFlightPut?.aborted).toBe(true);
        expect(inFlightPresign?.aborted).toBe(true);
      });
    } finally {
      conflict.resolve(presignedPart(2));
      latePresign.resolve(presignedPart(3));
      releasePut.resolve();
    }

    expect(await screen.findByRole('alert')).toHaveTextContent(conflictMessage);
    await waitFor(() => expect(onUploaded).toHaveBeenCalledOnce());
    expect(onUploaded).toHaveBeenCalledWith(expect.objectContaining({ id: 2 }));
    expect(vi.mocked(presignUploadPart).mock.calls.map(([uploadId, partNo]) => [uploadId, partNo]))
      .toEqual([['upload-1', 1], ['upload-1', 2], ['upload-1', 3], ['upload-2', 1]]);
    expect(vi.mocked(putPresignedPart).mock.calls.map(([url]) => url))
      .toEqual([presignedPart(1).url, presignedPart(1, 'upload-2').url]);
    expect(uploadPart).not.toHaveBeenCalled();
    expect(completeUpload).toHaveBeenCalledOnce();
    expect(completeUpload).toHaveBeenCalledWith('upload-2');
  });

  it('续传命中 409 指纹冲突时显示中文错误并阻止后端分片拼串', async () => {
    const file = new File(['abcde'], '原讲义.pdf');
    localStorage.setItem(pendingUploadsKey, JSON.stringify([{
      userId: 7, materialId: 21, uploadId: 'conflict-upload', filename: file.name, title: '原讲义',
      type: 'LECTURE_PDF', totalParts: 1, fileSize: 5,
    }]));
    vi.mocked(listActiveUploads).mockResolvedValue([{
      uploadId: 'conflict-upload', materialId: 21, materialTitle: '原讲义', materialType: 'LECTURE_PDF',
      totalParts: 1, doneParts: 0, uploadedParts: [], createdAt: '2026-12-03T10:00:00',
    }]);
    vi.mocked(getUploadStatus).mockResolvedValue({
      uploadId: 'conflict-upload', materialId: 21, totalParts: 1, doneParts: 0, status: 'INIT', uploadedParts: [],
    });
    vi.mocked(presignUploadPart).mockRejectedValue(new ApiError(
      '文件指纹或大小与原上传会话不一致，请重新选择原文件或重新上传。',
      409,
      'UPLOAD_FINGERPRINT_MISMATCH',
    ));
    render(<MaterialUpload userId={7} />);

    const input = await screen.findByLabelText(`原文件：${file.name}`);
    fireEvent.change(input, { target: { files: [file] } });

    await waitFor(() => expect(screen.getByRole('alert'))
      .toHaveTextContent('文件指纹或大小与原上传会话不一致，请重新选择原文件或重新上传。'));
    expect(uploadPart).not.toHaveBeenCalled();
    expect(completeUpload).not.toHaveBeenCalled();
    expect(screen.getByText('原讲义')).toBeVisible();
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

    fireEvent.change(screen.getByLabelText('选择讲义或课件文件'), { target: { files: [new File(['md'], '笔记.md')] } });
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
    fireEvent.change(screen.getByLabelText('选择讲义或课件文件'), {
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
    await waitFor(() => expect(getIlearnSession).toHaveBeenCalledTimes(1));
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
      fireEvent.change(screen.getByLabelText('选择课程录像文件'), {
        target: {
          files: [
            new File(['mp4'], '课堂.mp4', { type: 'video/mp4' }),
            new File(['mkv'], '录屏.mkv', { type: 'video/x-matroska' }),
          ],
        },
      });
      fireEvent.change(screen.getByLabelText('选择讲义或课件文件'), {
        target: { files: [new File(['pdf'], '讲义.pdf', { type: 'application/pdf' })] },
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

  it('desktop 模式点击上传课程录像卡片直接选择本机视频并免拷贝导入（支持多选）', async () => {
    const onUploaded = vi.fn();
    const pickVideoFile = vi.fn().mockResolvedValue([
      'C:\\Users\\34321\\Videos\\第一讲.mp4',
      'C:\\Users\\34321\\Videos\\第二讲.mp4',
    ]);
    window.sujistudyDesktop = { pickVideoFile };
    vi.mocked(importLocalVideoPath).mockImplementation(async (path) => ({
      id: path.includes('第二讲') ? 902 : 901,
      title: path.split(/[\\/]/).pop() || '本机视频',
      materialType: 'VIDEO',
      status: 'CREATED',
    }));
    render(<MaterialUpload deployMode="desktop" onUploaded={onUploaded} />);

    const videoCard = (await screen.findByRole('heading', { name: '上传课程录像' })).closest<HTMLElement>('.upload-card')!;
    expect(within(videoCard).getByText('免拷贝引用本机视频')).toBeVisible();
    fireEvent.click(within(videoCard).getByRole('button', { name: '选择本机视频' }));

    await waitFor(() => expect(pickVideoFile).toHaveBeenCalledOnce());
    await waitFor(() => expect(importLocalVideoPath).toHaveBeenCalledTimes(2));
    expect(importLocalVideoPath).toHaveBeenCalledWith('C:\\Users\\34321\\Videos\\第一讲.mp4', '');
    expect(importLocalVideoPath).toHaveBeenCalledWith('C:\\Users\\34321\\Videos\\第二讲.mp4', '');
    await waitFor(() => expect(onUploaded).toHaveBeenCalledTimes(2));
    expect(await screen.findByText('已引用本机视频《第二讲.mp4》')).toBeVisible();
  });

  it('desktop 模式非视频卡片直接调用原生选择器免拷贝引用本机文档', async () => {
    const onUploaded = vi.fn();
    const pickMaterialFiles = vi.fn().mockResolvedValue(['C:\\Users\\34321\\Downloads\\2023期末试卷B.docx']);
    window.sujistudyDesktop = { pickVideoFile: vi.fn(), pickMaterialFiles };
    vi.mocked(importLocalFilePath).mockResolvedValue({
      id: 910,
      title: '2023期末试卷B.docx',
      materialType: 'PAST_EXAM',
      status: 'PROCESSING',
    });
    render(<MaterialUpload deployMode="desktop" onUploaded={onUploaded} />);

    const examCard = (await screen.findByRole('heading', { name: '上传试卷 / 小测' })).closest<HTMLElement>('.upload-card')!;
    fireEvent.click(within(examCard).getByRole('button', { name: '选择本机文件' }));

    await waitFor(() => expect(pickMaterialFiles).toHaveBeenCalledWith('exam'));
    await waitFor(() => expect(importLocalFilePath).toHaveBeenCalledWith(
      'C:\\Users\\34321\\Downloads\\2023期末试卷B.docx', 'PAST_EXAM', '',
    ));
    expect(await screen.findByText('已引用本机文件《2023期末试卷B.docx》')).toBeVisible();
    expect(onUploaded).toHaveBeenCalledOnce();
    expect(within(examCard).getByText('ZIP（含 .md）')).toBeVisible();
    expect(screen.queryByRole('button', { name: '导入 ZIP 压缩包' })).toBeNull();
  });

  it('desktop 模式保留学在吉大与直链导入，直接引用本机视频免拷贝导入', async () => {
    const onUploaded = vi.fn();
    render(<MaterialUpload deployMode="desktop" onUploaded={onUploaded} />);

    expect(await screen.findByRole('heading', { name: '从学在吉大导入' })).toBeVisible();
    expect(screen.getByText('通过视频链接直接导入')).toBeVisible();
    expect(screen.queryByText('引用本机视频路径（免拷贝）')).toBeNull();
    expect(screen.queryByLabelText('本机视频标题')).toBeNull();
    expect(screen.queryByLabelText('本机视频路径')).toBeNull();
  });

  it('desktop 模式上传录像不再展示重复的长篇提示，且不阻断流程', async () => {
    window.sujistudyDesktop = { pickVideoFile: vi.fn().mockResolvedValue([]) };
    render(<MaterialUpload deployMode="desktop" />);
    expect(await screen.findByRole('button', { name: '选择本机视频' })).toBeVisible();
    expect(screen.queryByText(/通过云端体验转发服务器/)).toBeNull();
    expect(screen.queryByText(/不限制视频时长与识别页数/)).toBeNull();
    expect(screen.queryByRole('button', { name: '上传 0 个文件' })).toBeNull();
    expect(screen.getAllByRole('button', { name: '选择文件' })).not.toHaveLength(0);
  });
});
