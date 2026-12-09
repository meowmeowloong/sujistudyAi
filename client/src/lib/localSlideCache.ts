type LocalSlideEntry = { url: string; file: File };

const localSlideEntries = new Map<number, LocalSlideEntry>();
const pptxExtension = /\.pptx$/i;
const pptxMime = 'application/vnd.openxmlformats-officedocument.presentationml.presentation';

/**
 * 仅接受 pptx-preview 能够渲染的 .pptx 原文件，排除 .ppt 与其它文档格式。
 */
export function isPreviewableSlideFile(file: File): boolean {
  if (!file) return false;
  const name = (file.name || '').trim();
  const mime = (file.type || '').split(';')[0].trim().toLowerCase();
  if (/\.[^./\\]+$/.test(name)) return pptxExtension.test(name);
  return mime === pptxMime;
}

/**
 * 为当前标签页刚上传成功的 PPTX 注册内存 ObjectURL，重复注册时释放旧引用。
 */
export function registerLocalSlide(materialId: number, file: File): string | null {
  if (!Number.isFinite(materialId) || materialId <= 0 || !isPreviewableSlideFile(file)) {
    return null;
  }
  if (typeof URL === 'undefined' || typeof URL.createObjectURL !== 'function') {
    return null;
  }
  const nextUrl = URL.createObjectURL(file);
  const previous = localSlideEntries.get(materialId);
  if (previous && previous.url !== nextUrl && typeof URL.revokeObjectURL === 'function') {
    URL.revokeObjectURL(previous.url);
  }
  localSlideEntries.set(materialId, { url: nextUrl, file });
  return nextUrl;
}

export function getLocalSlideUrl(materialId: number): string | null {
  return localSlideEntries.get(materialId)?.url ?? null;
}

/**
 * 原样预览需要读取原始二进制，ObjectURL 只用于占位与释放。
 */
export function getLocalSlideFile(materialId: number): File | null {
  return localSlideEntries.get(materialId)?.file ?? null;
}

export function hasLocalSlide(materialId: number): boolean {
  return localSlideEntries.has(materialId);
}

export function revokeLocalSlide(materialId: number): void {
  const existing = localSlideEntries.get(materialId);
  if (!existing) return;
  localSlideEntries.delete(materialId);
  if (typeof URL !== 'undefined' && typeof URL.revokeObjectURL === 'function') {
    URL.revokeObjectURL(existing.url);
  }
}

export function clearLocalSlides(): void {
  if (typeof URL !== 'undefined' && typeof URL.revokeObjectURL === 'function') {
    for (const entry of localSlideEntries.values()) {
      URL.revokeObjectURL(entry.url);
    }
  }
  localSlideEntries.clear();
}

if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
  window.addEventListener('pagehide', (event) => {
    if (!event.persisted) clearLocalSlides();
  });
  window.addEventListener('beforeunload', () => clearLocalSlides());
}
