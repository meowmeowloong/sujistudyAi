import { ListVideo, MapPin, Play, ScanText, Square, X } from 'lucide-react';
import { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import {
  getMaterial, getMaterialMarkdown, getPreviewToken, getToken, listMaterialAssets, listQuestions,
  ocrMaterialAssets, parseLocator, refreshPreviewToken,
} from '../api';
import type { Material, MaterialAsset, PackEvidence, Question } from '../api';
import { errorMessage, evidenceKind, formatOptions, formatTime, locatorNumber, questionNumber } from '../lib/formatters';
import { isMarkdownTitle } from '../lib/materials';
import { useVideoPreview } from '../lib/useMaterialPreview';
import MaterialPagePreview from './MaterialPagePreview';
import RichText from './RichText';

export type PreviewSelection =
  | { kind: 'evidence'; evidence: PackEvidence; title?: string | null; pointName?: string }
  | { kind: 'material'; material: Material };
type OpenSummary = (material: Material, trigger: HTMLButtonElement) => void;

// 「材料 122 · 题号 13」这类内部标识不再作为界面标题。
function isInternalLocator(value: string) {
  return /^材料\s*\d+/.test(value.trim());
}

// 出处标题优先取材料真实标题，取不到才回退到「材料 <id>」。
function useMaterialTitle(materialId: number | undefined): string | null {
  const [title, setTitle] = useState<string | null>(null);

  useEffect(() => {
    if (materialId === undefined) return;
    const controller = new AbortController();
    setTitle(null);
    void getMaterial(materialId, controller.signal).then((material) => {
      if (!controller.signal.aborted) setTitle(material.title);
    }).catch(() => {
      // 标题只影响文案，取不到时保留回退写法。
    });
    return () => controller.abort();
  }, [materialId]);

  return title;
}

function QuestionPreview({ materialId, number, snippet, baseTitle }: {
  materialId: number;
  number: string;
  snippet: string | null;
  baseTitle: string;
}) {
  const [question, setQuestion] = useState<Question | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [locatedPage, setLocatedPage] = useState<number | null>(null);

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
  const pageNo = locatorNumber(question?.pageNo) ?? locatorNumber(question?.slideNo);

  if (locatedPage !== null) {
    return <MaterialPagePreview materialId={materialId} initialPage={locatedPage}
      title={`${baseTitle} · 第 ${locatedPage} 页`} snippet={snippet} />;
  }

  return <>
    <h3>{`${baseTitle} · 第 ${number} 题`}</h3>
    {pageNo ? <button type="button" className="preview-locate" onClick={() => setLocatedPage(pageNo)}>
      <MapPin aria-hidden="true" /> 定位到第 {pageNo} 页
    </button> : null}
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
  const materialTitle = useMaterialTitle(materialId);
  // 界面不再展示「材料 122 · 题号 13」这类内部标识：调用方给的标题可用就用，
  // 否则取材料真实标题，都取不到才回退到「材料 <id>」。
  const usableTitle = title && !isInternalLocator(title) ? title : null;
  const baseTitle = usableTitle ?? materialTitle ?? (materialId === undefined ? '' : `材料 ${materialId}`);
  if (materialId && kind === 'page' && page) {
    return <MaterialPagePreview materialId={materialId} initialPage={page}
      title={`${baseTitle || title || `材料 ${materialId}`} · 第 ${page} 页`} snippet={evidence.snippet} />;
  }
  if (materialId && kind === 'question' && number) {
    return <QuestionPreview materialId={materialId} number={number} snippet={evidence.snippet}
      baseTitle={baseTitle || title || `材料 ${materialId}`} />;
  }
  if (materialId && kind === 'video') {
    const videoTitle = baseTitle || title || `材料 ${materialId}`;
    return <VideoPreview materialId={materialId} start={locatorNumber(locator.startMs)}
      end={locatorNumber(locator.endMs)} title={videoTitle} snippet={evidence.snippet}
      onSummary={(trigger) => onVideoSummary({ id: materialId, title: videoTitle, materialType: 'VIDEO' }, trigger)} />;
  }
  return <>
    {title && <h3>{title}</h3>}
    <RichText text={evidence.snippet || '暂无证据摘录'} />
  </>;
}

function MarkdownPreview({ materialId, title }: { materialId: number; title: string }) {
  const [text, setText] = useState<string | null>(null);
  const [assets, setAssets] = useState<MaterialAsset[]>([]);
  const [previewToken, setPreviewToken] = useState<string | undefined>(() => getPreviewToken());
  const [error, setError] = useState('');
  const [ocrBusy, setOcrBusy] = useState(false);
  const [ocrStopping, setOcrStopping] = useState(false);
  const [ocrNotice, setOcrNotice] = useState('');
  const stopRequestedRef = useRef(false);
  const mountedRef = useRef(true);

  useEffect(() => {
    mountedRef.current = true;
    const controller = new AbortController();
    setText(null);
    setAssets([]);
    setError('');
    setOcrNotice('');
    stopRequestedRef.current = false;
    setOcrStopping(false);
    void getMaterialMarkdown(materialId, controller.signal).then((content) => {
      if (!controller.signal.aborted) setText(content);
    }).catch((cause: unknown) => {
      if (!controller.signal.aborted) setError(errorMessage(cause));
    });
    void listMaterialAssets(materialId, controller.signal).then((items) => {
      if (!controller.signal.aborted && Array.isArray(items)) setAssets(items);
    }).catch(() => {
      // 资产列表只增强图片 OCR 展示，获取失败不阻塞正文阅读。
    });
    if (!getPreviewToken() && getToken()) {
      void refreshPreviewToken().then((token) => {
        if (!controller.signal.aborted && token) setPreviewToken(token);
      }).catch(() => {
        // 单个图片加载失败时还会自行重试刷新令牌。
      });
    }
    return () => {
      mountedRef.current = false;
      stopRequestedRef.current = true;
      controller.abort();
    };
  }, [materialId]);

  const assetsByKey = useMemo(() => new Map(assets.map((item) => [item.objectKey, item])), [assets]);
  const recognizedCount = assets.filter((item) => Boolean(item.ocrText?.trim())).length;
  const emptyCount = assets.filter((item) => !item.ocrText?.trim() && item.ocrStatus === 'EMPTY').length;
  const failedCount = assets.filter((item) => !item.ocrText?.trim() && item.ocrStatus === 'FAILED').length;
  const processedCount = recognizedCount + emptyCount + failedCount;
  const pendingCount = Math.max(0, assets.length - processedCount);
  const progressPercent = assets.length > 0 ? Math.round((processedCount / assets.length) * 100) : 0;

  async function runAssetOcr({ retryFailed = false } = {}) {
    if (ocrBusy) return;
    setOcrBusy(true);
    setOcrStopping(false);
    stopRequestedRef.current = false;
    setOcrNotice('');
    let batchRecognized = 0;
    let batchFailed = 0;
    try {
      while (!stopRequestedRef.current) {
        const result = await ocrMaterialAssets(materialId, { maxImages: 4, retryFailed });
        batchRecognized += result.recognized;
        batchFailed += result.failed;
        const refreshed = await listMaterialAssets(materialId);
        if (!mountedRef.current) return;
        const nextAssets = Array.isArray(refreshed) ? refreshed : [];
        setAssets(nextAssets);
        // 每批完成后检查剩余数量；失败重试模式下只跑一轮避免死循环。
        if (result.remaining <= 0 || (result.recognized === 0 && result.failed === 0) || retryFailed) {
          const parts = [`本次新识别 ${batchRecognized} 张`];
          if (batchFailed > 0) parts.push(`失败 ${batchFailed} 张`);
          if (result.remaining === 0) parts.push('已全部处理完成');
          setOcrNotice(parts.join('，'));
          break;
        }
        setOcrNotice(`已识别 ${batchRecognized} 张，失败 ${batchFailed} 张，剩余 ${result.remaining} 张…`);
        // 顺便保持预览令牌鲜活，避免长时间批处理后图片变 401。
        if (!getPreviewToken() && getToken()) {
          const token = await refreshPreviewToken().catch(() => null);
          if (mountedRef.current && token) setPreviewToken(token);
        }
      }
      if (stopRequestedRef.current && mountedRef.current) {
        setOcrNotice(`已暂停：本次新识别 ${batchRecognized} 张，失败 ${batchFailed} 张（进度已保存，可随时继续）`);
      }
    } catch (cause) {
      if (mountedRef.current) {
        setOcrNotice(errorMessage(cause) || '图片识别失败，请检查视觉模型配置。');
      }
    } finally {
      if (mountedRef.current) {
        setOcrBusy(false);
        setOcrStopping(false);
      }
    }
  }

  return <>
    <h3>{title}</h3>
    {assets.length > 0 && <div className="preview-markdown-toolbar">
      <div className="preview-markdown-actions">
        <button type="button" disabled={ocrBusy || pendingCount === 0} onClick={() => void runAssetOcr()}>
          <ScanText aria-hidden="true" />
          {ocrBusy
            ? `正在识别全部图片（${processedCount}／${assets.length}）`
            : pendingCount > 0
              ? `识别全部图片（${processedCount}／${assets.length}）`
              : `已全部处理（${assets.length}）`}
        </button>
        {ocrBusy && <button type="button" disabled={ocrStopping}
          onClick={() => { stopRequestedRef.current = true; setOcrStopping(true); }}>
          <Square aria-hidden="true" />
          {ocrStopping ? '正在停止…' : '停止'}
        </button>}
        {!ocrBusy && failedCount > 0 && <button type="button" onClick={() => void runAssetOcr({ retryFailed: true })}>
          重试失败项（{failedCount}）
        </button>}
      </div>
      {(ocrBusy || processedCount > 0) && <div className="preview-ocr-progress">
        <progress value={processedCount} max={assets.length} aria-label="图片识别进度" />
        <span className="muted">{progressPercent}% · 已识别 {recognizedCount} · 无文字 {emptyCount}{failedCount > 0 ? ` · 失败 ${failedCount}` : ''}</span>
      </div>}
      {ocrNotice && <span className="muted" role="status">{ocrNotice}</span>}
    </div>}
    {error && <p className="error" role="alert">{error}</p>}
    {!error && text === null && <p className="muted" role="status">正在加载 Markdown…</p>}
    {text !== null && <div className="preview-markdown" role="region" aria-label="Markdown 预览">
      <RichText text={text} materialId={materialId} assetsByKey={assetsByKey} previewToken={previewToken} />
    </div>}
  </>;
}

function MaterialPreview({ material, onOpenSummary }: { material: Material; onOpenSummary: OpenSummary }) {
  if (material.materialType === 'VIDEO') {
    return <VideoPreview materialId={material.id} title={material.title}
      onSummary={(trigger) => onOpenSummary(material, trigger)} />;
  }
  // 纯文本类材料没有页面图，直接渲染 Markdown 正文。
  if (isMarkdownTitle(material.title)) {
    return <MarkdownPreview materialId={material.id} title={material.title} />;
  }
  return <MaterialPagePreview materialId={material.id} initialPage={1} title={material.title} />;
}

export default function PreviewPanel({ selection, onClose, onOpenSummary }: {
  selection: PreviewSelection | null;
  onClose: () => void;
  onOpenSummary: OpenSummary;
}) {
  const heading = useRef<HTMLHeadingElement>(null);
  const selectionKey = selection === null ? null
    : selection.kind === 'material' ? `material-${selection.material.id}`
      : JSON.stringify([selection.evidence.id, selection.evidence.evType, selection.evidence.locatorJson,
        selection.title, selection.pointName]);

  useLayoutEffect(() => {
    if (selectionKey === null) return;
    if (window.matchMedia?.('(min-width: 65rem)').matches) {
      heading.current?.focus({ preventScroll: true });
    } else {
      heading.current?.focus();
    }
  }, [selectionKey]);

  return <aside className="panel preview" id="preview-panel" aria-labelledby="preview-heading">
    <header className="preview-header">
      <h2 id="preview-heading" ref={heading} tabIndex={-1}>
        {selection === null ? '原文对照' : selection.kind === 'material' ? '材料预览' : '出处预览'}
      </h2>
      <button type="button" aria-label="关闭预览" title="关闭预览" onClick={onClose}>
        <X aria-hidden="true" />
      </button>
    </header>
    {selection === null
      ? <p className="preview-empty">已开启三栏对照阅读。点击左侧讲义中的证据胶囊、老师课堂叮嘱或历年原题，即可在此并排对照原文、课件与录像。</p>
      : selection.kind === 'material'
        ? <MaterialPreview key={selectionKey ?? undefined} material={selection.material} onOpenSummary={onOpenSummary} />
        : <>
          {selection.pointName && <p className="muted">{selection.pointName}</p>}
          <EvidencePreview key={selectionKey ?? undefined} evidence={selection.evidence} title={selection.title} onVideoSummary={onOpenSummary} />
        </>}
  </aside>;
}
