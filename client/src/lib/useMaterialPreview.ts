import { useEffect, useRef, useState } from 'react';
import type { SyntheticEvent } from 'react';
import { getPreviewToken, getToken, isPreviewTokenExpired, materialPreviewUrl, refreshPreviewToken } from '../api';
import { getLocalVideoUrl, revokeLocalVideo } from './localVideoCache';

interface PreviewSource {
  materialId: number;
  page?: number;
  enabled: boolean;
  token?: string;
  src?: string;
  recovering?: boolean;
  retried?: boolean;
  failed?: boolean;
}

function initialSource(materialId: number, page: number | undefined, enabled: boolean): PreviewSource {
  const token = enabled ? getPreviewToken() : undefined;
  const src = enabled && (token || !getToken()) ? materialPreviewUrl(materialId, page) : undefined;
  return { materialId, page, enabled, token, src };
}

export function useMaterialPreview(materialId: number, page?: number, enabled = true) {
  const [source, setSource] = useState(() => initialSource(materialId, page, enabled));
  if (source.materialId !== materialId || source.page !== page || source.enabled !== enabled) {
    setSource(initialSource(materialId, page, enabled));
  }

  useEffect(() => {
    if (!source.enabled || (!source.recovering && (source.src || source.failed))) return;
    const sessionToken = getToken();
    let active = true;
    void refreshPreviewToken(source.token).then((token) => {
      if (!active || sessionToken !== getToken()) return;
      setSource({
        ...source,
        token: token ?? undefined,
        src: materialPreviewUrl(source.materialId, source.page),
        recovering: false,
        failed: !token || (source.recovering && token === source.token),
      });
    }).catch(() => {
      if (active && sessionToken === getToken()) setSource({ ...source, recovering: false, failed: true });
    });
    return () => { active = false; };
  }, [source]);

  function retry() {
    if (source.recovering) return true;
    if (!source.src || !getToken() || (source.retried && !isPreviewTokenExpired(source.token))) {
      if (!source.failed) setSource({ ...source, failed: true });
      return false;
    }
    setSource({ ...source, recovering: true, retried: true, failed: false });
    return true;
  }

  return { src: source.src, failed: source.failed, retry, expired: () => isPreviewTokenExpired(source.token) };
}

export function useVideoPreview(materialId: number) {
  const [local, setLocal] = useState(() => ({ materialId, url: getLocalVideoUrl(materialId) }));
  if (local.materialId !== materialId) setLocal({ materialId, url: getLocalVideoUrl(materialId) });
  const remote = useMaterialPreview(materialId, undefined, !local.url);
  const playback = useRef<{ materialId: number; seconds: number; playing: boolean } | null>(null);

  function renew(video: HTMLVideoElement) {
    if (remote.retry() && playback.current?.materialId !== materialId) {
      playback.current = { materialId, seconds: video.currentTime, playing: !video.paused };
    }
  }

  function onError({ currentTarget }: SyntheticEvent<HTMLVideoElement>) {
    if (local.url) {
      revokeLocalVideo(materialId);
      setLocal({ materialId, url: null });
      return;
    }
    renew(currentTarget);
  }

  function refreshIfExpired({ currentTarget }: SyntheticEvent<HTMLVideoElement>) {
    if (!local.url && remote.expired()) renew(currentTarget);
  }

  function restorePlayback(video: HTMLVideoElement) {
    const saved = playback.current;
    playback.current = null;
    if (!saved || saved.materialId !== materialId) return false;
    video.currentTime = saved.seconds;
    if (saved.playing) void video.play().catch(() => {});
    return true;
  }

  return { src: local.url ?? remote.src, failed: remote.failed, onError, refreshIfExpired, restorePlayback };
}
