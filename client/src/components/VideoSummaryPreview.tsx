import { Play, RefreshCw, Sparkles } from 'lucide-react';
import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { getVideoSummary, regenerateVideoSummary } from '../api';
import type { Material, VideoSummary } from '../api';
import { errorMessage, formatTime } from '../lib/formatters';
import { useVideoPreview } from '../lib/useMaterialPreview';

const summaryPollInterval = 2000;
const summaryMaxPolls = 240;

export default function VideoSummaryPreview({ material }: { material: Material }) {
  const { id: materialId, title } = material;
  const videoRef = useRef<HTMLVideoElement>(null);
  const sentenceList = useRef<HTMLUListElement>(null);
  const activeSentence = useRef<HTMLButtonElement>(null);
  const generationRequest = useRef<AbortController | null>(null);
  const [summary, setSummary] = useState<VideoSummary | null>(null);
  const [refreshKey, setRefreshKey] = useState(0);
  const [submitting, setSubmitting] = useState(false);
  const [statusError, setStatusError] = useState('');
  const [generateError, setGenerateError] = useState('');
  const [playbackError, setPlaybackError] = useState('');
  const [activeIndex, setActiveIndex] = useState(-1);
  const sentences = summary?.status === 'READY' ? summary.sentences : undefined;
  const preview = useVideoPreview(materialId);

  useLayoutEffect(() => {
    const video = videoRef.current;
    return () => { if (video && !video.paused) video.pause(); };
  }, []);

  useEffect(() => () => generationRequest.current?.abort(), []);

  useEffect(() => {
    const controller = new AbortController();
    let timer: number | undefined;
    let polls = 0;
    setStatusError('');

    async function readSummary() {
      try {
        const result = await getVideoSummary(materialId, controller.signal);
        if (controller.signal.aborted) return;
        setSummary(result);
        if (result.status !== 'GENERATING') return;
        if (polls === summaryMaxPolls) {
          setStatusError('总结仍在生成，可稍后刷新状态。');
          return;
        }
      } catch (cause) {
        if (controller.signal.aborted) return;
        if (polls === 0 || polls === summaryMaxPolls) {
          setStatusError(errorMessage(cause));
          return;
        }
      }
      timer = window.setTimeout(() => {
        polls += 1;
        void readSummary();
      }, summaryPollInterval);
    }

    void readSummary();
    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [materialId, refreshKey]);

  const updateActiveSentence = useCallback(() => {
    const ms = Math.round((videoRef.current?.currentTime ?? 0) * 1000);
    setActiveIndex((current) => {
      let next = -1;
      let latestStart = -Infinity;
      for (const [index, { startMs, endMs }] of sentences?.entries() ?? []) {
        if (ms < startMs || ms >= endMs || startMs < latestStart) continue;
        // 共享起点的句子沿用当前选择，避免点击后被时间更新切回。
        if (startMs === latestStart && index !== current) continue;
        next = index;
        latestStart = startMs;
      }
      return next;
    });
  }, [sentences]);

  useLayoutEffect(updateActiveSentence, [updateActiveSentence]);

  useLayoutEffect(() => {
    const list = sentenceList.current;
    const sentence = activeSentence.current;
    if (!list || !sentence || list.clientHeight === 0) return;
    const viewportTop = list.getBoundingClientRect().top + list.clientTop;
    const viewportBottom = viewportTop + list.clientHeight;
    const { top, bottom } = sentence.getBoundingClientRect();
    if (top < viewportTop) list.scrollTop += top - viewportTop;
    else if (bottom > viewportBottom) list.scrollTop += Math.min(top - viewportTop, bottom - viewportBottom);
  }, [activeIndex, sentences]);

  async function generate() {
    if (generationRequest.current) return;
    const controller = new AbortController();
    generationRequest.current = controller;
    setSubmitting(true);
    setGenerateError('');
    setStatusError('');
    try {
      const result = await regenerateVideoSummary(materialId, controller.signal);
      if (controller.signal.aborted) return;
      setSummary(result);
      if (result.status === 'GENERATING') setRefreshKey((key) => key + 1);
    } catch (cause) {
      if (!controller.signal.aborted) setGenerateError(errorMessage(cause));
    } finally {
      generationRequest.current = null;
      if (!controller.signal.aborted) setSubmitting(false);
    }
  }

  function playFrom(index: number, startMs: number) {
    const video = videoRef.current;
    if (!video) return;
    setPlaybackError('');
    video.currentTime = startMs / 1000;
    setActiveIndex(index);
    updateActiveSentence();
    void video.play().catch((cause: unknown) => {
      if (video.isConnected && !(cause instanceof DOMException && cause.name === 'AbortError')) {
        setPlaybackError('无法播放视频，请用播放器重试。');
      }
    });
  }

  return <div className="video-summary-content">
    <div className="video-summary-player">
      <video ref={videoRef} controls preload="metadata" src={preview.src} aria-label={title}
        onTimeUpdate={updateActiveSentence} onError={preview.onError}
        onLoadedMetadata={(event) => { preview.restorePlayback(event.currentTarget); }}
        onSeeking={preview.refreshIfExpired} onPlay={preview.refreshIfExpired} />
      {(preview.failed || playbackError) && <p className="error" role="alert">
        {preview.failed ? '视频加载失败。' : playbackError}
      </p>}
    </div>
    <div className="video-summary-notes">
      {!summary && !statusError && <p className="muted" role="status">正在读取总结…</p>}
      {(submitting || summary?.status === 'GENERATING') && !statusError &&
        <p className="muted" role="status">总结生成中…</p>}
      {statusError && <>
        <p className="muted" role="status">{statusError}</p>
        <button type="button" onClick={() => setRefreshKey((key) => key + 1)}>
          <RefreshCw aria-hidden="true" /> 刷新状态
        </button>
      </>}
      {generateError && <p className="error" role="alert">{generateError}</p>}
      {!submitting && (summary?.status === 'FAILED' || summary?.status === 'MISSING') && <>
        {summary.status === 'FAILED' &&
          <p className="error" role="alert">{summary.error || '视频总结生成失败。'}</p>}
        <button type="button" className="primary" onClick={() => void generate()}>
          <Sparkles aria-hidden="true" /> {summary.status === 'FAILED' ? '重新生成' : '生成总结'}
        </button>
      </>}
      {sentences && <ul className="summary-sentences" ref={sentenceList} role="list" aria-label="视频总结句子">
        {sentences.map(({ text, startMs }, index) => <li key={index}>
          <button type="button" className="summary-sentence" ref={index === activeIndex ? activeSentence : null}
            aria-current={index === activeIndex || undefined} onClick={() => playFrom(index, startMs)}>
            <time dateTime={`PT${startMs / 1000}S`}>{formatTime(startMs)}</time>
            <span>{text}</span>
            <Play aria-hidden="true" />
          </button>
        </li>)}
      </ul>}
    </div>
  </div>;
}
