import { useEffect, useId, useRef, useState } from 'react';
import type { DragEvent, FormEvent } from 'react';
import {
  CloudUpload, GraduationCap, Link, Presentation, RotateCw, SquarePen, Trash2, Upload, Video, X,
} from 'lucide-react';
import {
  ApiError, completeUpload, createMaterial, deleteMaterial, getAuthConfig, getIlearnSession, getMaterial, getUploadStatus,
  importLocalFilePath, importLocalVideoPath, importVideoFromUrl, initUpload, listActiveUploads, presignUploadPart,
  putPresignedPart, uploadPart,
} from './api';
import type { AuthConfig, IlearnSessionView, Material, MaterialType } from './api';
import { GlassSelect } from './components/GlassSelect';
import IlearnImportModal from './components/IlearnImportModal';
import { errorMessage } from './lib/formatters';
import { computeFileFingerprint, computeZipFingerprint } from './lib/fileFingerprint';
import { registerLocalSlide } from './lib/localSlideCache';
import { registerLocalVideo } from './lib/localVideoCache';
import { inferMaterialType, materialTypes, stageLabels } from './lib/materials';

const chunkSize = 5 * 1024 * 1024;
const uploadConcurrency = 3;
const pendingUploadsKey = 'sujistudy.pendingUploads';

type PendingUploadRecord = {
  userId: number;
  materialId: number;
  uploadId: string;
  filename: string;
  title: string;
  type: MaterialType;
  totalParts: number;
  fileSize: number;
};

type InterruptedUpload = {
  uploadId: string;
  materialId: number;
  title: string;
  type: MaterialType;
  filename?: string;
  fileSize?: number;
  totalParts: number;
  doneParts: number;
  uploadedParts: number[];
  phase: 'idle' | 'resuming' | 'deleting';
  percent: number;
  error?: string;
};

type UploadItem = {
  id: number;
  filename: string;
  file?: File;
  title: string;
  type: MaterialType;
  typeInferred: boolean;
  fromExamCard?: boolean;
  ocrPagesSpec?: string;
  phase: 'queued' | 'uploading' | 'failed' | 'uploaded' | 'duplicate';
  percent: number;
  acknowledgedParts: number;
  fileHash?: string;
  material?: Material;
  uploadId?: string;
  error?: string;
};

type UploadCardKey = 'exam' | 'assignment' | 'lecture' | 'video';

const uploadCards: Record<UploadCardKey, {
  title: string;
  description: string;
  formats: string[];
  inputLabel: string;
  icon: typeof CloudUpload;
}> = {
  exam: {
    title: '上传试卷 / 小测',
    description: '可拖入或选择多份文件',
    formats: ['PDF', 'DOCX', 'MD', '图片', 'ZIP（含 .md）'],
    inputLabel: '选择试卷或小测文件',
    icon: CloudUpload,
  },
  assignment: {
    title: '上传作业题',
    description: '习题与课后练习',
    formats: ['PDF', 'DOCX', 'MD', '图片', 'ZIP（含 .md）'],
    inputLabel: '选择作业题文件',
    icon: SquarePen,
  },
  lecture: {
    title: '上传讲义 / 课件',
    description: 'PDF、PPT、Markdown 或笔记',
    formats: ['PDF', 'PPTX', 'DOCX', 'MD', 'ZIP（含 .md）'],
    inputLabel: '选择讲义或课件文件',
    icon: Presentation,
  },
  video: {
    title: '上传课程录像',
    description: '课程录屏视频',
    formats: ['MP4', 'MKV', 'MOV', 'WEBM'],
    inputLabel: '选择课程录像文件',
    icon: Video,
  },
};

const sideUploadCardKeys: UploadCardKey[] = ['assignment', 'lecture', 'video'];
const pdfDocumentTypes: MaterialType[] = ['LECTURE_PDF', 'PAST_EXAM', 'QUIZ', 'ASSIGNMENT'];

function defaultTypeForCard(key: UploadCardKey, filename: string): { type: MaterialType; inferred: boolean } {
  switch (key) {
    case 'exam':
      return { type: 'PAST_EXAM', inferred: true };
    case 'assignment':
      return { type: 'ASSIGNMENT', inferred: true };
    case 'video':
      return { type: 'VIDEO', inferred: true };
    case 'lecture':
      if (/\.(ppt|pptx)$/i.test(filename)) return { type: 'SLIDE', inferred: true };
      {
        const inferred = inferMaterialType(filename);
        return { type: inferred ?? 'LECTURE_PDF', inferred: Boolean(inferred) };
      }
  }
}

function normalizePickedPaths(picked: unknown): string[] {
  if (typeof picked === 'string') {
    const path = picked.trim();
    return path ? [path] : [];
  }
  if (Array.isArray(picked)) {
    return picked.flatMap((item) => normalizePickedPaths(item));
  }
  if (picked && typeof picked === 'object' && typeof (picked as { path?: unknown }).path === 'string') {
    const path = (picked as { path: string }).path.trim();
    return path ? [path] : [];
  }
  return [];
}

class PartUploadError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'PartUploadError';
  }
}

class FingerprintConflictError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'FingerprintConflictError';
  }
}

async function uploadPartWithPresign(
  uploadId: string,
  partNo: number,
  chunk: Blob,
  fileHash: string,
  fileSize: number,
  signal: AbortSignal,
) {
  let presigned: { url: string } | null = null;
  try {
    presigned = await presignUploadPart(uploadId, partNo, { fileHash, fileSize, partSize: chunk.size }, signal);
  } catch (cause) {
    if (signal.aborted) throw cause;
    if (cause instanceof ApiError) {
      if (cause.status === 409) {
        throw new FingerprintConflictError(
          cause.message || '文件指纹或大小与原上传会话不一致，请重新选择原文件或重新上传。',
        );
      }
      if (cause.status !== 501) throw cause;
    } else {
      throw cause;
    }
  }
  if (signal.aborted) return;
  if (presigned) {
    try {
      await putPresignedPart(presigned.url, chunk, signal);
      return;
    } catch (cause) {
      if (signal.aborted) throw cause;
      // MinIO 直传不可用时平滑回退后端中转接口。
    }
  }
  if (signal.aborted) return;
  await uploadPart(uploadId, partNo, chunk);
}

async function uploadPendingParts(
  uploadId: string,
  file: File,
  totalParts: number,
  uploadedSet: Set<number>,
  fileHash: string,
  signal: AbortSignal,
  onProgress: (doneParts: number) => void,
) {
  const pending: number[] = [];
  for (let partNo = 1; partNo <= totalParts; partNo += 1) {
    if (!uploadedSet.has(partNo)) pending.push(partNo);
  }
  if (pending.length === 0) return;
  const batchController = new AbortController();
  const batchSignal = batchController.signal;
  const abortBatch = () => batchController.abort(signal.reason);
  if (signal.aborted) abortBatch();
  else signal.addEventListener('abort', abortBatch, { once: true });
  try {
    let nextIndex = 0;
    let failure: unknown;
    async function worker() {
      while (failure === undefined && !batchSignal.aborted) {
        const partNo = pending[nextIndex];
        nextIndex += 1;
        if (partNo === undefined) return;
        const start = (partNo - 1) * chunkSize;
        const end = Math.min(start + chunkSize, file.size);
        try {
          await uploadPartWithPresign(uploadId, partNo, file.slice(start, end), fileHash, file.size, batchSignal);
          if (batchSignal.aborted) return;
          uploadedSet.add(partNo);
          onProgress(uploadedSet.size);
        } catch (cause) {
          if (signal.aborted) {
            abortBatch();
            return;
          }
          if (failure !== undefined) return;
          failure = cause;
          batchController.abort(cause);
          if (cause instanceof FingerprintConflictError) throw cause;
          const reason = errorMessage(cause);
          throw new PartUploadError(reason ? `第 ${partNo} 个分片上传失败：${reason}` : `第 ${partNo} 个分片上传失败`);
        }
      }
    }
    const workerCount = Math.min(uploadConcurrency, pending.length);
    const results = await Promise.allSettled(Array.from({ length: workerCount }, () => worker()));
    if (signal.aborted) return;
    const rejected = results.find((result): result is PromiseRejectedResult => result.status === 'rejected');
    if (rejected) throw rejected.reason;
    if (failure !== undefined) throw failure;
  } finally {
    signal.removeEventListener('abort', abortBatch);
  }
}

function readPendingUploads(): PendingUploadRecord[] {
  try {
    const raw = window.localStorage.getItem(pendingUploadsKey);
    if (!raw) return [];
    const parsed: unknown = JSON.parse(raw);
    return Array.isArray(parsed) ? parsed as PendingUploadRecord[] : [];
  } catch {
    return [];
  }
}

function writePendingUploads(records: PendingUploadRecord[]) {
  if (records.length === 0) {
    window.localStorage.removeItem(pendingUploadsKey);
  } else {
    window.localStorage.setItem(pendingUploadsKey, JSON.stringify(records));
  }
}

function upsertPendingUpload(record: PendingUploadRecord) {
  const existing = readPendingUploads().filter((entry) =>
    !(entry.userId === record.userId && (entry.uploadId === record.uploadId || entry.materialId === record.materialId)));
  existing.push(record);
  writePendingUploads(existing);
}

function removePendingUpload(uploadId: string, userId?: number) {
  const remaining = readPendingUploads().filter((entry) =>
    !(entry.uploadId === uploadId && (userId === undefined || entry.userId === userId)));
  writePendingUploads(remaining);
}

function prunePendingUploads(activeUploadIds: Set<string>, userId: number) {
  const remaining = readPendingUploads().filter((entry) =>
    entry.userId !== userId || activeUploadIds.has(entry.uploadId));
  writePendingUploads(remaining);
}

export default function MaterialUpload({
  userId, deployMode: deployModeProp, onUploaded, onMaterialDeleted, materials = [], materialsLoaded = false,
  isMaterialDeleted,
}: {
  userId?: number;
  deployMode?: AuthConfig['deployMode'];
  onUploaded?: (material: Material) => void;
  onMaterialDeleted?: (materialId: number) => void;
  materials?: Material[];
  materialsLoaded?: boolean;
  isMaterialDeleted?: (materialId: number) => boolean;
}) {
  const inputId = useId();
  const fileInputs = useRef<Partial<Record<UploadCardKey, HTMLInputElement | null>>>({});
  const [items, setItems] = useState<UploadItem[]>([]);
  const [interrupted, setInterrupted] = useState<InterruptedUpload[]>([]);
  const nextId = useRef(0);
  const dragDepths = useRef<Record<UploadCardKey, number>>({ exam: 0, assignment: 0, lecture: 0, video: 0 });
  const [draggingCard, setDraggingCard] = useState<UploadCardKey | null>(null);
  const [uploading, setUploading] = useState(false);
  const [configDeployMode, setConfigDeployMode] = useState<AuthConfig['deployMode'] | null>(deployModeProp ?? null);
  const deployMode = deployModeProp ?? configDeployMode;
  const [ilearnSession, setIlearnSession] = useState<IlearnSessionView | null>(null);
  const [ilearnTrigger, setIlearnTrigger] = useState<HTMLElement | null>(null);
  const [importUrl, setImportUrl] = useState('');
  const [importTitle, setImportTitle] = useState('');
  const [importing, setImporting] = useState(false);
  const [importError, setImportError] = useState('');
  const [importedTitle, setImportedTitle] = useState('');

  const [importingLocal, setImportingLocal] = useState(false);
  const [localImportError, setLocalImportError] = useState('');
  const [localImportedTitle, setLocalImportedTitle] = useState('');
  const [pickingLocal, setPickingLocal] = useState(false);
  const active = useRef(false);
  const lifetime = useRef<AbortController | null>(null);
  const onUploadedRef = useRef(onUploaded);
  onUploadedRef.current = onUploaded;
  const onMaterialDeletedRef = useRef(onMaterialDeleted);
  onMaterialDeletedRef.current = onMaterialDeleted;
  const isMaterialDeletedRef = useRef(isMaterialDeleted);
  isMaterialDeletedRef.current = isMaterialDeleted;
  const materialsRef = useRef(materials);
  materialsRef.current = materials;
  const materialsLoadedRef = useRef(materialsLoaded);
  materialsLoadedRef.current = materialsLoaded;

  useEffect(() => {
    const controller = new AbortController();
    lifetime.current = controller;
    if (deployModeProp) {
      setConfigDeployMode(deployModeProp);
      return () => controller.abort();
    }
    void Promise.resolve().then(() => {
      if (controller.signal.aborted) return;
      return getAuthConfig(controller.signal);
    }).then((config) => {
      if (!controller.signal.aborted) setConfigDeployMode(config?.deployMode ?? null);
    }).catch(() => {
      // 只有确认部署形态为本地版时才显示学在吉大与链接导入入口。
    });
    return () => controller.abort();
  }, [deployModeProp]);

  useEffect(() => {
    const controller = new AbortController();
    const localRecords = userId === undefined
      ? []
      : readPendingUploads().filter((entry) => entry.userId === userId);
    const localByUploadId = new Map(localRecords.map((entry) => [entry.uploadId, entry]));

    void listActiveUploads(controller.signal).then((activeList) => {
      if (controller.signal.aborted || !Array.isArray(activeList)) return;
      const existingIds = new Set(materialsRef.current.map((material) => material.id));
      const visibleActive = activeList.filter((entry) =>
        !isMaterialDeletedRef.current?.(entry.materialId)
        && (!materialsLoadedRef.current || existingIds.has(entry.materialId)));
      if (userId !== undefined) {
        prunePendingUploads(new Set(visibleActive.map((entry) => entry.uploadId)), userId);
      }
      setInterrupted(visibleActive.map((entry): InterruptedUpload => {
        const local = localByUploadId.get(entry.uploadId);
        return {
          uploadId: entry.uploadId,
          materialId: entry.materialId,
          title: entry.materialTitle || local?.title || local?.filename || `材料 #${entry.materialId}`,
          type: entry.materialType ?? local?.type ?? 'LECTURE_PDF',
          filename: local?.filename,
          fileSize: local?.fileSize,
          totalParts: entry.totalParts,
          doneParts: entry.doneParts,
          uploadedParts: entry.uploadedParts ?? [],
          phase: 'idle',
          percent: entry.totalParts > 0 ? Math.round((entry.doneParts / entry.totalParts) * 100) : 0,
        };
      }));
    }).catch(() => {
      // 获取中断任务失败时保持当前队列可用。
    });
    return () => controller.abort();
  }, [userId]);

  useEffect(() => {
    if (interrupted.length === 0) return;
    const existingIds = new Set(materials.map((material) => material.id));
    const removed = interrupted.filter((entry) =>
      isMaterialDeleted?.(entry.materialId)
      || (materialsLoaded && !existingIds.has(entry.materialId)));
    if (removed.length === 0) return;
    for (const entry of removed) {
      removePendingUpload(entry.uploadId, userId);
    }
    const removedUploadIds = new Set(removed.map((entry) => entry.uploadId));
    setInterrupted((previous) => previous.filter((entry) => !removedUploadIds.has(entry.uploadId)));
  }, [interrupted, materials, materialsLoaded, isMaterialDeleted, userId]);

  useEffect(() => {
    if (!uploading) return;
    function handleBeforeUnload(event: BeforeUnloadEvent) {
      event.preventDefault();
      event.returnValue = '';
    }
    window.addEventListener('beforeunload', handleBeforeUnload);
    return () => window.removeEventListener('beforeunload', handleBeforeUnload);
  }, [uploading]);

  useEffect(() => {
    if (deployMode !== 'local' && deployMode !== 'desktop') return;
    const controller = new AbortController();
    void Promise.resolve().then(() => {
      if (controller.signal.aborted) return;
      return getIlearnSession(controller.signal);
    }).then((result) => {
      if (controller.signal.aborted) return;
      setIlearnSession(result ?? {
        connected: false, studentName: null, studentNo: null, schoolName: null, updatedAt: null,
      });
    }).catch(() => {
      if (!controller.signal.aborted) {
        setIlearnSession({
          connected: false, studentName: null, studentNo: null, schoolName: null, updatedAt: null,
        });
      }
    });
    return () => controller.abort();
  }, [deployMode]);

  const locked = uploading || importing || importingLocal || interrupted.some((entry) => entry.phase !== 'idle');
  const queued = items.filter((item) => item.phase === 'queued');
  const materialsById = new Map(materials.map((material) => [material.id, material]));

  function addFiles(files: File[], card: UploadCardKey) {
    const added = files.map((file): UploadItem => {
      const { type, inferred } = defaultTypeForCard(card, file.name);
      return {
        id: ++nextId.current,
        file,
        filename: file.name,
        title: file.name,
        type,
        typeInferred: inferred,
        fromExamCard: card === 'exam',
        phase: 'queued',
        percent: 0,
        acknowledgedParts: 0,
      };
    });
    if (added.length) setItems((previous) => [...previous, ...added]);
  }

  function updateItem(id: number, changes: Partial<UploadItem>) {
    setItems((previous) => previous.map((item) => item.id === id ? { ...item, ...changes } : item));
  }

  function updateInterrupted(uploadId: string, changes: Partial<InterruptedUpload>) {
    setInterrupted((previous) => previous.map((entry) => entry.uploadId === uploadId ? { ...entry, ...changes } : entry));
  }

  async function transfer(item: UploadItem, signal: AbortSignal) {
    const { file } = item;
    if (!file) return;
    if (!file.size) {
      updateItem(item.id, { phase: 'failed', error: '文件为空，请重新选择。' });
      return;
    }

    updateItem(item.id, { phase: 'uploading', error: undefined });
    let material = item.material;
    let uploadId = item.uploadId;
    let fileHash = item.fileHash;
    const hadSession = Boolean(uploadId);
    const totalParts = Math.ceil(file.size / chunkSize);
    let operation = '创建材料';
    try {
      if (!fileHash) {
        operation = '计算文件指纹';
        fileHash = /\.zip$/i.test(file.name)
          ? `zip-sha256:${await computeZipFingerprint(file)}`
          : await computeFileFingerprint(file);
        if (signal.aborted) return;
        updateItem(item.id, { fileHash });
      }

      if (!material) {
        const title = item.title.trim() || file.name;
        const pagesSpec = item.ocrPagesSpec?.trim();
        material = pagesSpec
          ? await createMaterial(item.type, title, pagesSpec)
          : await createMaterial(item.type, title);
        if (signal.aborted) return;
        updateItem(item.id, { material });
      }

      if (!uploadId) {
        operation = '初始化上传';
        let session;
        try {
          session = await initUpload(material.id, totalParts, { fileHash, fileSize: file.size });
        } catch (cause) {
          if (!(cause instanceof ApiError) || cause.code !== 'DUPLICATE_MATERIAL' || !cause.materialId) throw cause;
          await deleteMaterial(material.id);
          if (signal.aborted) return;
          const existing = await getMaterial(cause.materialId, signal);
          if (signal.aborted) return;
          updateItem(item.id, { phase: 'duplicate', file: undefined, material: existing });
          return existing;
        }
        if (signal.aborted) return;
        uploadId = session.uploadId;
        updateItem(item.id, { uploadId });
        if (userId !== undefined) {
          upsertPendingUpload({
            userId,
            materialId: material.id,
            uploadId,
            filename: item.filename,
            title: item.title.trim() || file.name,
            type: item.type,
            totalParts,
            fileSize: file.size,
          });
        }
      }

      let uploadedSet = new Set<number>();
      let alreadyCompleted = false;
      if (hadSession) {
        operation = '读取上传进度';
        const status = await getUploadStatus(uploadId, signal);
        if (signal.aborted) return;
        if (status?.status === 'DONE') {
          alreadyCompleted = true;
        } else if (status?.uploadedParts) {
          uploadedSet = new Set(status.uploadedParts);
        } else {
          for (let partNo = 1; partNo <= item.acknowledgedParts; partNo += 1) {
            uploadedSet.add(partNo);
          }
        }
      }

      if (!alreadyCompleted) {
        operation = '分片上传';
        await uploadPendingParts(uploadId, file, totalParts, uploadedSet, fileHash, signal, (doneParts) => {
          updateItem(item.id, {
            acknowledgedParts: doneParts,
            percent: Math.round((doneParts / totalParts) * 100),
          });
        });
        if (signal.aborted) return;

        operation = '合并文件';
        await completeUpload(uploadId);
        if (signal.aborted) return;
      }

      if (userId !== undefined) {
        removePendingUpload(uploadId, userId);
      }
      if (item.type === 'VIDEO') {
        registerLocalVideo(material.id, file);
      }
      if (item.type === 'SLIDE') {
        registerLocalSlide(material.id, file);
      }
      updateItem(item.id, { phase: 'uploaded', file: undefined });
      return { ...material, status: 'PROCESSING', preprocessStage: null, preprocessError: null };
    } catch (cause) {
      if (signal.aborted) return;
      const reason = errorMessage(cause);
      const message = cause instanceof PartUploadError || cause instanceof FingerprintConflictError
        ? reason
        : reason ? `${operation}失败：${reason}` : `${operation}失败`;
      updateItem(item.id, { phase: 'failed', error: message });
    }
  }

  async function startUploads(selected: UploadItem[]) {
    const signal = lifetime.current?.signal;
    if (!signal || signal.aborted || active.current || selected.length === 0) return;
    active.current = true;
    setUploading(true);
    try {
      for (const item of selected) {
        const material = await transfer(item, signal);
        if (signal.aborted) return;
        if (material) onUploadedRef.current?.(material);
      }
    } finally {
      active.current = false;
      if (!signal.aborted) setUploading(false);
    }
  }

  async function resumeInterrupted(entry: InterruptedUpload, file: File) {
    const signal = lifetime.current?.signal;
    if (!signal || signal.aborted || active.current) return;
    if (!file.size) {
      updateInterrupted(entry.uploadId, { error: '文件为空，请重新选择原文件。' });
      return;
    }
    if (entry.fileSize !== undefined && file.size !== entry.fileSize) {
      updateInterrupted(entry.uploadId, {
        error: `文件大小与原文件不一致（原文件 ${entry.fileSize} 字节，当前 ${file.size} 字节），请重新选择原文件。`,
      });
      return;
    }
    const totalParts = Math.ceil(file.size / chunkSize);
    if (totalParts !== entry.totalParts) {
      updateInterrupted(entry.uploadId, {
        error: `文件大小与原分片总数（${entry.totalParts} 片）不一致，请重新选择原文件。`,
      });
      return;
    }

    active.current = true;
    setUploading(true);
    updateInterrupted(entry.uploadId, { phase: 'resuming', error: undefined });
    let operation = '读取上传进度';
    try {
      operation = '计算文件指纹';
      const fileHash = /\.zip$/i.test(file.name)
        ? `zip-sha256:${await computeZipFingerprint(file)}`
        : await computeFileFingerprint(file);
      if (signal.aborted) return;
      operation = '读取上传进度';
      const status = await getUploadStatus(entry.uploadId, signal);
      if (signal.aborted) return;
      if (status.status === 'EXPIRED') {
        throw new Error('上传会话已过期，请放弃并清理后重新上传');
      }
      const uploadedSet = new Set(status.uploadedParts ?? entry.uploadedParts);
      if (status.status !== 'DONE') {
        operation = '分片上传';
        await uploadPendingParts(entry.uploadId, file, totalParts, uploadedSet, fileHash, signal, (doneParts) => {
          updateInterrupted(entry.uploadId, {
            doneParts,
            percent: Math.round((doneParts / totalParts) * 100),
          });
        });
        if (signal.aborted) return;
        operation = '合并文件';
        await completeUpload(entry.uploadId);
        if (signal.aborted) return;
      }

      removePendingUpload(entry.uploadId, userId);
      setInterrupted((previous) => previous.filter((item) => item.uploadId !== entry.uploadId));
      if (entry.type === 'VIDEO') {
        registerLocalVideo(entry.materialId, file);
      }
      if (entry.type === 'SLIDE') {
        registerLocalSlide(entry.materialId, file);
      }
      const resumedMaterial: Material = {
        id: entry.materialId,
        title: entry.title,
        materialType: entry.type,
        status: 'PROCESSING',
        preprocessStage: null,
        preprocessError: null,
      };
      setItems((previous) => [...previous, {
        id: ++nextId.current,
        filename: entry.filename ?? entry.title,
        title: entry.title,
        type: entry.type,
        typeInferred: true,
        phase: 'uploaded',
        percent: 100,
        acknowledgedParts: totalParts,
        material: resumedMaterial,
        uploadId: entry.uploadId,
      }]);
      onUploadedRef.current?.(resumedMaterial);
    } catch (cause) {
      if (signal.aborted) return;
      const reason = errorMessage(cause);
      const message = cause instanceof PartUploadError || cause instanceof FingerprintConflictError
        ? reason
        : reason ? `${operation}失败：${reason}` : `${operation}失败`;
      updateInterrupted(entry.uploadId, {
        phase: 'idle',
        error: message,
      });
    } finally {
      active.current = false;
      if (!signal.aborted) setUploading(false);
    }
  }

  async function abandonInterrupted(entry: InterruptedUpload) {
    const signal = lifetime.current?.signal;
    if (!signal || signal.aborted || active.current) return;
    active.current = true;
    updateInterrupted(entry.uploadId, { phase: 'deleting', error: undefined });
    try {
      await deleteMaterial(entry.materialId);
      if (signal.aborted) return;
      removePendingUpload(entry.uploadId, userId);
      setInterrupted((previous) => previous.filter((item) => item.uploadId !== entry.uploadId));
      onMaterialDeletedRef.current?.(entry.materialId);
    } catch (cause) {
      if (!signal.aborted) {
        updateInterrupted(entry.uploadId, {
          phase: 'idle',
          error: errorMessage(cause) || '清理中断任务失败，请重试。',
        });
      }
    } finally {
      active.current = false;
    }
  }

  async function importVideo(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const signal = lifetime.current?.signal;
    const url = importUrl.trim();
    if (!signal || signal.aborted || active.current || !url) return;
    active.current = true;
    setImporting(true);
    setImportError('');
    setImportedTitle('');
    try {
      const material = await importVideoFromUrl(url, importTitle.trim());
      if (signal.aborted) return;
      setImportUrl('');
      setImportTitle('');
      setImportedTitle(material.title);
      onUploadedRef.current?.(material);
    } catch (cause) {
      if (!signal.aborted) setImportError(errorMessage(cause) || '视频导入失败，请重试。');
    } finally {
      active.current = false;
      if (!signal.aborted) setImporting(false);
    }
  }

  const canPickLocalVideo = typeof window !== 'undefined' && typeof window.sujistudyDesktop?.pickVideoFile === 'function';
  const canPickLocalFile = typeof window !== 'undefined' && typeof window.sujistudyDesktop?.pickMaterialFiles === 'function';

  async function pickLocalAndImport(key: UploadCardKey) {
    const bridge = typeof window === 'undefined' ? undefined : window.sujistudyDesktop;
    const signal = lifetime.current?.signal;
    if (pickingLocal || active.current || !signal || signal.aborted) return;
    const isVideo = key === 'video';
    const pick = isVideo
      ? (bridge?.pickVideoFile ? () => bridge.pickVideoFile!() : undefined)
      : (bridge?.pickMaterialFiles ? () => bridge.pickMaterialFiles!(key) : undefined);
    if (typeof pick !== 'function') return;
    setPickingLocal(true);
    setLocalImportError('');
    setLocalImportedTitle('');
    try {
      const paths = normalizePickedPaths(await pick());
      if (signal.aborted || paths.length === 0) return;
      active.current = true;
      setImportingLocal(true);
      for (const path of paths) {
        const material = isVideo
          ? await importLocalVideoPath(path, '')
          : await importLocalFilePath(path, localTypeForCard(key, path), '');
        if (signal.aborted) return;
        const label = isVideo ? '本机视频' : '本机文件';
        setLocalImportedTitle(`${label}《${material?.title ?? path}》`);
        if (material) onUploadedRef.current?.(material);
      }
    } catch (cause) {
      if (!signal.aborted) {
        setLocalImportError(errorMessage(cause) || (isVideo ? '本机视频引用失败，请检查路径后重试。' : '本机文件引用失败，请检查路径后重试。'));
      }
    } finally {
      active.current = false;
      if (!signal.aborted) {
        setPickingLocal(false);
        setImportingLocal(false);
      }
    }
  }

  function localTypeForCard(key: UploadCardKey, filePath: string): MaterialType {
    if (key === 'exam') return 'PAST_EXAM';
    if (key === 'assignment') return 'ASSIGNMENT';
    if (key === 'video') return 'VIDEO';
    return /\.(ppt|pptx)$/i.test(filePath) ? 'SLIDE' : 'LECTURE_PDF';
  }

  function cardDropHandlers(key: UploadCardKey) {
    return {
      onDragEnter(event: DragEvent<HTMLDivElement>) {
        if (!event.dataTransfer.types.includes('Files')) return;
        event.preventDefault();
        if (locked) return;
        dragDepths.current[key] += 1;
        setDraggingCard(key);
      },
      onDragOver(event: DragEvent<HTMLDivElement>) {
        if (!event.dataTransfer.types.includes('Files')) return;
        event.preventDefault();
        event.dataTransfer.dropEffect = locked ? 'none' : 'copy';
      },
      onDragLeave() {
        dragDepths.current[key] = Math.max(0, dragDepths.current[key] - 1);
        if (!dragDepths.current[key]) {
          setDraggingCard((current) => current === key ? null : current);
        }
      },
      onDrop(event: DragEvent<HTMLDivElement>) {
        event.preventDefault();
        dragDepths.current[key] = 0;
        setDraggingCard(null);
        if (!locked) addFiles(Array.from(event.dataTransfer.files), key);
      },
    };
  }

  function renderUploadCard(key: UploadCardKey, main = false) {
    const card = uploadCards[key];
    const Icon = card.icon;
    const headingId = key === 'exam' ? `${inputId}-heading` : `${inputId}-${key}-heading`;
    const descriptionId = `${inputId}-${key}-description`;
    const Heading = main ? 'h2' : 'h3';
    const desktopLocalVideo = key === 'video' && deployMode === 'desktop' && canPickLocalVideo;
    const desktopLocalFile = key !== 'video' && deployMode === 'desktop' && canPickLocalFile;
    const desktopZeroCopy = desktopLocalVideo || desktopLocalFile;
    const description = desktopLocalVideo ? '免拷贝引用本机视频' : card.description;
    const actionLabel = desktopLocalVideo
      ? (pickingLocal ? '正在选择…' : importingLocal ? '正在引用…' : '选择本机视频')
      : desktopLocalFile
        ? (pickingLocal ? '正在选择…' : importingLocal ? '正在引用…' : '选择本机文件')
        : '选择文件';
    return <div
      key={key}
      className={`upload-card glass upload-card--${key}${main ? ' upload-main-card' : ''}${draggingCard === key && !locked ? ' is-dragging' : ''}`}
      role="group"
      aria-labelledby={headingId}
      aria-describedby={descriptionId}
      {...cardDropHandlers(key)}
    >
      <div className="upload-card-heading">
        <span className="upload-card-icon"><Icon aria-hidden="true" /></span>
        <Heading id={headingId}>{card.title}</Heading>
      </div>
      {desktopLocalFile
        ? <ul id={descriptionId} className="upload-format-chips" role="list" aria-label="支持格式">
          {card.formats.map((format) => <li key={format} className="upload-format-chip">{format}</li>)}
        </ul>
        : <p id={descriptionId} className="upload-card-description muted">{description}</p>}
      <button type="button" className="upload-card-button"
        disabled={locked || (desktopZeroCopy && (pickingLocal || importingLocal))}
        onClick={() => {
          if (desktopZeroCopy) {
            void pickLocalAndImport(key);
          } else {
            fileInputs.current[key]?.click();
          }
        }}>
        <Upload aria-hidden="true" />
        {actionLabel}
      </button>
      <input
        ref={(node) => { fileInputs.current[key] = node; }}
        hidden
        type="file"
        multiple
        disabled={locked}
        aria-label={card.inputLabel}
        onChange={(event) => {
          if (event.target.files) addFiles(Array.from(event.target.files), key);
          event.target.value = '';
        }}
      />
    </div>;
  }

  return <section className="upload-panel" aria-labelledby={`${inputId}-heading`}>
    <div className="upload-dropzone upload-deck">
      <div className="upload-card-grid">
        {renderUploadCard('exam', true)}
        <div className="upload-side-cards">
          {sideUploadCardKeys.map((key) => renderUploadCard(key))}
        </div>
      </div>
      {deployMode === 'desktop' && importingLocal && <p role="status">正在读取本机材料并加入材料库…</p>}
      {deployMode === 'desktop' && localImportedTitle && <p role="status">已引用{localImportedTitle}</p>}
      {deployMode === 'desktop' && localImportError && <p className="error" role="alert">{localImportError}</p>}
      {(deployMode === 'local' || deployMode === 'desktop') && <div className="upload-ilearn">
        <div className="upload-ilearn-heading">
          <h3><GraduationCap aria-hidden="true" />从学在吉大导入</h3>
          {ilearnSession?.connected
            ? <span className="badge badge-done">
              已连接{ilearnSession.studentName || ilearnSession.studentNo
                ? ` · ${ilearnSession.studentName || ilearnSession.studentNo}` : ''}
            </span>
            : <span className="badge">未连接</span>}
        </div>
        <p className="muted">登录吉大统一身份认证，按课程勾选导入课堂录播与平台字幕。</p>
        <button type="button" aria-haspopup="dialog" disabled={locked}
          onClick={(event) => setIlearnTrigger(event.currentTarget)}>
          <GraduationCap aria-hidden="true" />打开学在吉大导入
        </button>
      </div>}
    </div>

    {items.length > 0 && <form className="upload-form" onSubmit={(event) => {
      event.preventDefault();
      void startUploads(queued);
    }}>
      <ol className="upload-queue" aria-label="上传队列" role="list">
        {items.map((item) => {
          const fieldId = `${inputId}-${item.id}`;
          const material = item.material ? materialsById.get(item.material.id) : undefined;
          const stage = material?.preprocessStage;
          const prepared = material?.status === 'READY';
          const failed = material?.status === 'FAILED';
          const isPdf = /\.pdf$/i.test(item.filename);
          const isDocumentType = pdfDocumentTypes.includes(item.type);
          const showQuickSwitch = item.fromExamCard || item.type === 'PAST_EXAM' || item.type === 'QUIZ';
          return <li className="upload-item" key={item.id}>
            <div className="upload-item-heading">
              <strong>{item.filename}</strong>
              {item.phase !== 'uploading' && <button type="button" title="移出队列" disabled={locked}
                aria-label={`移出队列：${item.filename}`}
                onClick={() => setItems((previous) => previous.filter(({ id }) => id !== item.id))}>
                <X aria-hidden="true" />
              </button>}
            </div>
            {item.phase === 'queued' && <div className="upload-item-fields">
              {showQuickSwitch && <div className="upload-quick-switch" role="group" aria-label={`快速切换真题或小测：${item.filename}`}>
                <button type="button" className="upload-quick-pill" aria-pressed={item.type === 'PAST_EXAM'} disabled={locked}
                  onClick={() => updateItem(item.id, { type: 'PAST_EXAM', typeInferred: true })}>真题</button>
                <button type="button" className="upload-quick-pill" aria-pressed={item.type === 'QUIZ'} disabled={locked}
                  onClick={() => updateItem(item.id, { type: 'QUIZ', typeInferred: true })}>小测</button>
              </div>}
              <div>
                <label htmlFor={`${fieldId}-type`}>材料类型</label>
                <GlassSelect
                  id={`${fieldId}-type`}
                  aria-label="材料类型"
                  value={item.type}
                  disabled={locked}
                  options={Object.entries(materialTypes).map(([type, { label }]) => ({
                    value: type,
                    label,
                  }))}
                  onChange={(value) => updateItem(item.id, { type: value as MaterialType })}
                />
              </div>
              <div>
                <label htmlFor={`${fieldId}-title`}>标题</label>
                <input id={`${fieldId}-title`} value={item.title} disabled={locked} placeholder="默认使用文件名"
                  onChange={(event) => updateItem(item.id, { title: event.target.value })} />
              </div>
              {isPdf && isDocumentType && <div className="upload-pages-field">
                <label htmlFor={`${fieldId}-ocr-pages`}>识别页码范围</label>
                <input id={`${fieldId}-ocr-pages`} value={item.ocrPagesSpec ?? ''} disabled={locked}
                  placeholder="默认全部页码，或填 1-5, 8"
                  onChange={(event) => updateItem(item.id, { ocrPagesSpec: event.target.value })} />
                <p className="muted">留空将识别全部页码，不限制页数。</p>
              </div>}
              <p id={`${fieldId}-description`} className="muted">{materialTypes[item.type].description}</p>
              {!item.typeInferred && <p className="muted">未能根据扩展名识别类型，已默认设为「讲义与笔记」，请核对（可切换）。</p>}
            </div>}
            {item.phase === 'uploading' && <>
              <progress className="upload-progress" value={item.percent} max={100} aria-label={`${item.filename} 上传进度`} />
              <p className="muted">{item.acknowledgedParts === Math.ceil((item.file?.size ?? 0) / chunkSize)
                ? '正在合并文件…' : `上传中 ${item.percent}%`}</p>
            </>}
            {item.phase === 'failed' && <div className="upload-error">
              <p className="error" role="alert">{item.error}</p>
              {!!item.file?.size && <button type="button" disabled={locked} onClick={() => void startUploads([item])}
                aria-label={`继续上传：${item.filename}`}>继续上传</button>}
            </div>}
            {item.phase === 'duplicate' && <p className="muted" role="status">已存在相同材料，无需重复上传</p>}
            {item.phase === 'uploaded' && <p className={failed ? 'error' : 'muted'} role="status">
              {prepared ? '预处理完成' : failed ? '预处理失败' : stage ? stageLabels[stage] ?? '正在预处理' : '已上传，等待预处理'}
            </p>}
          </li>;
        })}
      </ol>
      {(queued.length > 0 || uploading) && <div className="upload-actions">
        <button type="submit" className="primary" disabled={locked}>
          <Upload aria-hidden="true" />{uploading ? '正在上传…' : `上传 ${queued.length} 个文件`}
        </button>
      </div>}
    </form>}

    {interrupted.length > 0 && <section className="upload-interrupted" aria-label="中断的上传任务">
      <h3>未完成的上传任务</h3>
      <div className="upload-queue">
        {interrupted.map((entry) => {
          const resumeInputId = `${inputId}-resume-${entry.uploadId}`;
          const fileLabel = `原文件：${entry.filename ?? entry.title}`;
          return <article className="upload-item upload-interrupted-item" key={entry.uploadId}>
            <div className="upload-item-heading">
              <strong>{entry.title}</strong>
              <span className="badge">{materialTypes[entry.type]?.label ?? entry.type}</span>
            </div>
            {entry.filename && entry.filename !== entry.title && <p className="muted">{entry.filename}</p>}
            {entry.phase === 'idle' && (
              <p className="muted">传输已中断（页面刷新会停止浏览器上传 · 已上传 {entry.doneParts}／{entry.totalParts} 片）</p>
            )}
            {entry.phase === 'resuming' && <>
              <progress className="upload-progress" value={entry.percent} max={100} aria-label={`${entry.title} 续传进度`} />
              <p className="muted">{entry.percent >= 100 ? '正在合并文件…' : `正在续传 ${entry.percent}%`}</p>
            </>}
            {entry.phase === 'deleting' && <p className="muted" role="status">正在清理…</p>}
            {entry.error && <p className="error" role="alert">{entry.error}</p>}
            {entry.phase === 'idle' && <div className="upload-interrupted-actions">
              <label className={`upload-resume-label${locked ? ' is-disabled' : ''}`} htmlFor={resumeInputId}>
                <RotateCw aria-hidden="true" />选择原文件续传
              </label>
              <input id={resumeInputId} className="visually-hidden" type="file" disabled={locked}
                aria-label={fileLabel}
                onChange={(event) => {
                  const selected = event.target.files?.[0];
                  event.target.value = '';
                  if (selected) void resumeInterrupted(entry, selected);
                }} />
              <button type="button" className="danger-action" disabled={locked}
                onClick={() => void abandonInterrupted(entry)}>
                <Trash2 aria-hidden="true" />放弃并清理
              </button>
            </div>}
          </article>;
        })}
      </div>
    </section>}

    {(deployMode === 'local' || deployMode === 'desktop') && <>
      <details className="upload-import">
        <summary><Link aria-hidden="true" />通过视频链接直接导入</summary>
        <form className="upload-form" onSubmit={(event) => void importVideo(event)}>
          <label htmlFor={`${inputId}-url`}>视频链接</label>
          <input id={`${inputId}-url`} type="url" value={importUrl} placeholder="https://..."
            disabled={locked} onChange={(event) => setImportUrl(event.target.value)} />
          <label htmlFor={`${inputId}-import-title`}>标题</label>
          <input id={`${inputId}-import-title`} value={importTitle} placeholder="默认使用页面标题或文件名"
            disabled={locked} onChange={(event) => setImportTitle(event.target.value)} />
          <button type="submit" className="primary" disabled={locked || !importUrl.trim()}>
            {importing ? '正在导入…' : '导入视频'}
          </button>
        </form>
        {importing && <p role="status">正在下载视频，大文件可能需要几分钟…</p>}
        {importedTitle && <p role="status">已导入《{importedTitle}》</p>}
        {importError && <p className="error" role="alert">{importError}</p>}
      </details>

      {ilearnTrigger && <IlearnImportModal session={ilearnSession} trigger={ilearnTrigger}
        onSessionChange={setIlearnSession}
        onUploaded={(material) => onUploadedRef.current?.(material)}
        onClose={() => setIlearnTrigger(null)} />}
    </>}
  </section>;
}
