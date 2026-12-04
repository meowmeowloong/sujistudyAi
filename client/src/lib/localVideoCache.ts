const localVideoUrls = new Map<number, string>();
const fallbackOnlyExtensions = /\.(mkv|avi|flv|wmv|rmvb|mov|webm|ts|m2ts)$/i;

/**
 * 仅允许浏览器原生可直接播放的 MP4／M4V 视频进入当前会话内存缓存。
 */
export function isDirectlyPlayableVideoFile(file: File): boolean {
  if (!file) return false;
  const mime = (file.type || '').trim().toLowerCase();
  const name = (file.name || '').trim().toLowerCase();
  if (fallbackOnlyExtensions.test(name)) return false;
  if (mime === 'video/mp4' || mime.startsWith('video/mp4;')) return true;
  return mime === '' && /\.(mp4|m4v)$/i.test(name);
}

/**
 * 为当前标签页刚上传成功的本地视频注册内存 ObjectURL，重复注册时释放旧引用。
 */
export function registerLocalVideo(materialId: number, file: File): string | null {
  if (!Number.isFinite(materialId) || materialId <= 0 || !isDirectlyPlayableVideoFile(file)) {
    return null;
  }
  if (typeof URL === 'undefined' || typeof URL.createObjectURL !== 'function') {
    return null;
  }
  const nextUrl = URL.createObjectURL(file);
  const previous = localVideoUrls.get(materialId);
  if (previous && previous !== nextUrl && typeof URL.revokeObjectURL === 'function') {
    URL.revokeObjectURL(previous);
  }
  localVideoUrls.set(materialId, nextUrl);
  return nextUrl;
}

export function getLocalVideoUrl(materialId: number): string | null {
  return localVideoUrls.get(materialId) ?? null;
}

export function revokeLocalVideo(materialId: number): void {
  const existing = localVideoUrls.get(materialId);
  if (!existing) return;
  localVideoUrls.delete(materialId);
  if (typeof URL !== 'undefined' && typeof URL.revokeObjectURL === 'function') {
    URL.revokeObjectURL(existing);
  }
}

export function clearLocalVideos(): void {
  if (typeof URL !== 'undefined' && typeof URL.revokeObjectURL === 'function') {
    for (const url of localVideoUrls.values()) {
      URL.revokeObjectURL(url);
    }
  }
  localVideoUrls.clear();
}

if (typeof window !== 'undefined' && typeof window.addEventListener === 'function') {
  window.addEventListener('pagehide', (event) => {
    if (!event.persisted) clearLocalVideos();
  });
  window.addEventListener('beforeunload', () => clearLocalVideos());
}
