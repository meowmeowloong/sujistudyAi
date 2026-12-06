import { ListVideo, Play, X } from 'lucide-react';
import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { listQuestions, parseLocator } from '../api';
import type { Material, PackEvidence, Question } from '../api';
import { errorMessage, evidenceKind, formatOptions, formatTime, locatorNumber, materialLocator, questionNumber } from '../lib/formatters';
import { useVideoPreview } from '../lib/useMaterialPreview';
import MaterialPagePreview from './MaterialPagePreview';
import RichText from './RichText';

export type PreviewSelection =
  | { kind: 'evidence'; evidence: PackEvidence; title?: string | null; pointName?: string }
  | { kind: 'material'; material: Material };
type OpenSummary = (material: Material, trigger: HTMLButtonElement) => void;

function QuestionPreview({ materialId, number, snippet, title }: {
  materialId: number;
  number: string;
  snippet: string | null;
  title: string;
}) {
  const [question, setQuestion] = useState<Question | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');

  useEffect(() => {
    const controller = new AbortController();
    void listQuestions(materialId, controller.signal).then((questions) => {
      if (controller.signal.aborted) return;
      const candidates = questions.filter((item) => item.questionNo === number);
      const matching = snippet ? candidates.find(({ stem }) =>
        stem && (stem.includes(snippet) || snippet.includes(stem))) : undefined;
      setQuestion(matching ?? candidates.reduce<Question | null>((longest, item) =>
        longest === null || (item.stem?.length ?? 0) > (longest.stem?.length ?? 0) ? item : longest, null));
    }).catch((cause: unknown) => {
      if (!controller.signal.aborted) setError(errorMessage(cause));
    }).finally(() => {
      if (!controller.signal.aborted) setLoading(false);
    });
    return () => controller.abort();
  }, [materialId, number, snippet]);

  const { options, fallback } = formatOptions(question?.optionsJson);

  return <>
    <h3>{title}</h3>
    {loading && <p className="muted" role="status">正在加载题目…</p>}
    {error && <p className="error" role="alert">{error}</p>}
    <RichText text={question?.stem || snippet} />
    {options.length > 0 && <ul className="preview-options" role="list" aria-label="题目选项">
      {options.map(({ label, text }, index) => <li key={`${label}:${index}`}>
        <span className="preview-option-label">{label}．</span>
        <RichText text={text} />
      </li>)}
    </ul>}
    {fallback && <p className="preserve">{fallback}</p>}
    {question?.answer && <div className="preview-answer">
      <h4>答案</h4>
      <RichText text={question.answer} />
    </div>}
  </>;
}

function VideoPreview({ materialId, start, end, title, snippet, onSummary }: {
  materialId: number;
  start?: number;
  end?: number;
  title: string;
  snippet?: string | null;
  onSummary: (trigger: HTMLButtonElement) => void;
}) {
  const videoRef = useRef<HTMLVideoElement>(null);
  const [currentMs, setCurrentMs] = useState(0);
  const [playbackError, setPlaybackError] = useState('');
  const preview = useVideoPreview(materialId);

  useLayoutEffect(() => {
    const video = videoRef.current;
    return () => { if (video && !video.paused) video.pause(); };
  }, []);

  function seek(ms: number, play: boolean) {
    const video = videoRef.current;
    if (!video) return;
    video.currentTime = ms / 1000;
    setCurrentMs(video.currentTime * 1000);
    if (!play) return;
    setPlaybackError('');
    void video.play().catch((cause: unknown) => {
      if (!(cause instanceof DOMException && cause.name === 'AbortError')) {
        setPlaybackError('无法播放视频，请用播放器重试。');
      }
    });
  }

  return <>
    <h3>{title}</h3>
    <video ref={videoRef} controls preload="metadata" src={preview.src} aria-label={title}
      onLoadedMetadata={(event) => {
        if (!preview.restorePlayback(event.currentTarget) && start !== undefined) seek(start, false);
      }}
      onTimeUpdate={(event) => setCurrentMs(event.currentTarget.currentTime * 1000)}
      onSeeking={preview.refreshIfExpired} onPlay={preview.refreshIfExpired} onError={preview.onError} />
    <div className="preview-timecodes">
      {start !== undefined && <button type="button" aria-label={`播放起点 ${formatTime(start)}`} onClick={() => seek(start, true)}>
        <Play aria-hidden="true" /> {formatTime(start)}
      </button>}
      {end !== undefined && <button type="button" aria-label={`播放终点 ${formatTime(end)}`} onClick={() => seek(end, true)}>
        <Play aria-hidden="true" /> {formatTime(end)}
      </button>}
      <span className="muted">当前 {formatTime(currentMs)}</span>
      <button type="button" aria-haspopup="dialog" onClick={(event) => {
        const video = videoRef.current;
        if (video && !video.paused) video.pause();
        onSummary(event.currentTarget);
      }}><ListVideo aria-hidden="true" />视频总结</button>
    </div>
    {(preview.failed || playbackError) && <>
      <p className="error" role="alert">{preview.failed ? '视频加载失败。' : playbackError}</p>
      {snippet && <RichText text={snippet} />}
    </>}
  </>;
}

function EvidencePreview({ evidence, title, onVideoSummary }: {
  evidence: PackEvidence;
  title?: string | null;
  onVideoSummary: OpenSummary;
}) {
  const locator = parseLocator(evidence.locatorJson);
  const materialId = locatorNumber(locator.materialId);
  const kind = evidenceKind(evidence.evType);
  const page = locatorNumber(locator.page) || locatorNumber(locator.slide);
  const number = questionNumber(locator.question);
  if (materialId && kind === 'page' && page) {
    const heading = title && title !== materialLocator(evidence) ? title : `材料 ${materialId}`;
    return <MaterialPagePreview materialId={materialId} initialPage={page} title={heading}
      snippet={evidence.snippet} />;
  }
  if (materialId && kind === 'question' && number) {
    return <QuestionPreview materialId={materialId} number={number} snippet={evidence.snippet}
      title={title ?? `材料 ${materialId} · 题号 ${number}`} />;
  }
  if (materialId && kind === 'video') {
    const videoTitle = title ?? `材料 ${materialId} · 视频`;
    return <VideoPreview materialId={materialId} start={locatorNumber(locator.startMs)}
      end={locatorNumber(locator.endMs)} title={videoTitle} snippet={evidence.snippet}
      onSummary={(trigger) => onVideoSummary({ id: materialId, title: videoTitle, materialType: 'VIDEO' }, trigger)} />;
  }
  return <>
    {title && <h3>{title}</h3>}
    <RichText text={evidence.snippet || '暂无证据摘录'} />
  </>;
}

function MaterialPreview({ material, onOpenSummary }: { material: Material; onOpenSummary: OpenSummary }) {
  if (material.materialType === 'VIDEO') {
    return <VideoPreview materialId={material.id} title={material.title}
      onSummary={(trigger) => onOpenSummary(material, trigger)} />;
  }
  return <MaterialPagePreview materialId={material.id} initialPage={1} title={material.title} />;
}

export default function PreviewPanel({ selection, onClose, onOpenSummary }: {
  selection: PreviewSelection;
  onClose: () => void;
  onOpenSummary: OpenSummary;
}) {
  const heading = useRef<HTMLHeadingElement>(null);
  const selectionKey = selection.kind === 'material' ? `material-${selection.material.id}`
    : JSON.stringify([selection.evidence.id, selection.evidence.evType, selection.evidence.locatorJson,
      selection.title, selection.pointName]);

  useLayoutEffect(() => {
    if (window.matchMedia?.('(min-width: 65rem)').matches) {
      heading.current?.focus({ preventScroll: true });
    } else {
      heading.current?.focus();
    }
  }, [selectionKey]);

  return <aside className="panel preview" id="preview-panel" aria-labelledby="preview-heading">
    <header className="preview-header">
      <h2 id="preview-heading" ref={heading} tabIndex={-1}>{selection.kind === 'material' ? '材料预览' : '出处预览'}</h2>
      <button type="button" aria-label="关闭预览" title="关闭预览" onClick={onClose}>
        <X aria-hidden="true" />
      </button>
    </header>
    {selection.kind === 'material' ? <MaterialPreview key={selectionKey} material={selection.material} onOpenSummary={onOpenSummary} /> : <>
      {selection.pointName && <p className="muted">{selection.pointName}</p>}
      <EvidencePreview key={selectionKey} evidence={selection.evidence} title={selection.title} onVideoSummary={onOpenSummary} />
    </>}
  </aside>;
}
