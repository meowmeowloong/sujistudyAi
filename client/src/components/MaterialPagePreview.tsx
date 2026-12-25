import { ChevronLeft, ChevronRight, Maximize2, X } from 'lucide-react';
import { useEffect, useId, useLayoutEffect, useRef, useState } from 'react';
import { getMaterial, getMaterialPageText } from '../api';
import type { PageTextBlock } from '../api';
import { getLocalSlideFile } from '../lib/localSlideCache';
import { useMaterialPreview } from '../lib/useMaterialPreview';
import PptxSlidePreview from './PptxSlidePreview';
import RichText from './RichText';

function PageControls({ page, pageCount, onPageChange }: {
  page: number;
  pageCount: number | null;
  onPageChange: (page: number) => void;
}) {
  return <div className="preview-page-controls">
    {pageCount !== null && <button type="button" disabled={page <= 1}
      onClick={() => onPageChange(Math.min(page - 1, pageCount))}>
      <ChevronLeft aria-hidden="true" /> 上一页
    </button>}
    <span role="status">第 {page} 页{pageCount === null ? '' : `，共 ${pageCount} 页`}</span>
    {pageCount !== null && <button type="button" disabled={page >= pageCount} onClick={() => onPageChange(page + 1)}>
      下一页 <ChevronRight aria-hidden="true" />
    </button>}
  </div>;
}

export default function MaterialPagePreview({ materialId, initialPage, title, snippet }: {
  materialId: number;
  initialPage: number;
  title: string;
  snippet?: string | null;
}) {
  const [page, setPage] = useState(initialPage);
  const [pageCount, setPageCount] = useState<number | null>(null);
  const [materialTitle, setMaterialTitle] = useState('');
  const [materialType, setMaterialType] = useState<string | null>(null);
  const [zoomed, setZoomed] = useState(false);
  const [pageText, setPageText] = useState<{ page: number; blocks: PageTextBlock[] | null } | null>(null);
  // 本标签页刚上传的 PPTX 原文件只存在于内存缓存，命中时直接用原样预览替换页面图片。
  const [localSlide, setLocalSlide] = useState(() => ({ materialId, file: getLocalSlideFile(materialId) }));
  if (localSlide.materialId !== materialId) {
    setLocalSlide({ materialId, file: getLocalSlideFile(materialId) });
  }
  const heading = useRef<HTMLHeadingElement>(null);
  const thumbnail = useRef<HTMLButtonElement>(null);
  const lightbox = useRef<HTMLDialogElement>(null);
  const closeButton = useRef<HTMLButtonElement>(null);
  const lightboxTitle = useId();
  const slideFile = materialType === null || materialType === 'SLIDE' ? localSlide.file : null;
  const { src, failed, retry } = useMaterialPreview(materialId, page, !slideFile);

  useEffect(() => {
    const controller = new AbortController();
    void getMaterial(materialId, controller.signal).then((material) => {
      if (controller.signal.aborted) return;
      setMaterialTitle(material.title);
      setMaterialType(material.materialType ?? null);
      const count = material.pageCount;
      if (typeof count === 'number' && Number.isSafeInteger(count) && count > 0) setPageCount(count);
    }).catch(() => {
      // The cited image can still be opened when the total page count is unavailable.
    });
    return () => controller.abort();
  }, [materialId]);

  // 页面图片拿不到时回退到该页解析文本，文本也取不到才保留原来的错误提示。
  useEffect(() => {
    if (!failed) {
      setPageText(null);
      return;
    }
    const controller = new AbortController();
    setPageText({ page, blocks: null });
    void getMaterialPageText(materialId, page, controller.signal).then((result) => {
      if (controller.signal.aborted) return;
      setPageText({ page, blocks: result.blocks });
    }).catch(() => {
      if (controller.signal.aborted) return;
      setPageText({ page, blocks: [] });
    });
    return () => controller.abort();
  }, [failed, materialId, page]);

  useLayoutEffect(() => {
    const dialog = lightbox.current;
    if (!zoomed || !dialog) return;
    dialog.showModal();
    closeButton.current?.focus({ preventScroll: true });
    return () => { if (dialog.open) dialog.close(); };
  }, [zoomed]);

  function closeLightbox() {
    lightbox.current?.close();
    setZoomed(false);
    (thumbnail.current ?? heading.current)?.focus({ preventScroll: true });
  }

  const label = `${materialTitle || title} · 第 ${page} 页`;
  const current = pageText && pageText.page === page ? pageText.blocks : null;
  const pageTextBody = current && current.length > 0 ? <div className="preview-page-text"
    role="region" aria-label={`第 ${page} 页解析文本`}>
    {current.map((block, index) => <RichText key={`${block.type}:${index}`} text={block.text} materialId={materialId} />)}
  </div> : null;
  const imageError = <div className="preview-page-error">
    {pageTextBody ?? (current === null ? <p className="muted" role="status">正在读取第 {page} 页解析文本…</p> : <>
      <p className="error" role="alert">第 {page} 页图片加载失败。</p>
      {page === initialPage && snippet !== undefined && <RichText text={snippet || '暂无证据摘录'} />}
    </>)}
  </div>;
  const loading = <p className="muted" role="status">正在加载第 {page} 页图片…</p>;

  if (slideFile) {
    return <section className="preview-page">
      <h3 ref={heading} tabIndex={-1}>{title}</h3>
      <p className="muted">已载入上传的原文件，按原样版式展示全部页面。</p>
      <PptxSlidePreview file={slideFile} label={materialTitle || title} />
    </section>;
  }

  return <section className="preview-page">
    <h3 ref={heading} tabIndex={-1}>{title}</h3>
    <PageControls page={page} pageCount={pageCount} onPageChange={setPage} />
    {failed ? imageError : !src ? loading : <button type="button" className="preview-page-thumbnail" ref={thumbnail}
      aria-label={`放大查看第 ${page} 页`} aria-haspopup="dialog" onClick={() => setZoomed(true)}>
      <img key={src} src={src} alt={label} onError={retry} />
      <span><Maximize2 aria-hidden="true" /> 查看原图</span>
    </button>}
    {zoomed && <dialog className="preview-lightbox" ref={lightbox} aria-labelledby={lightboxTitle}
      onCancel={(event) => { event.preventDefault(); closeLightbox(); }}>
      <header className="preview-lightbox-header">
        <h2 id={lightboxTitle}>原图预览</h2>
        <button type="button" ref={closeButton} aria-label="关闭原图预览" onClick={closeLightbox}>
          <X aria-hidden="true" />
        </button>
      </header>
      <PageControls page={page} pageCount={pageCount} onPageChange={setPage} />
      {failed ? imageError : !src ? loading : <img className="preview-lightbox-image" key={src} src={src} alt={label}
        onError={retry} />}
    </dialog>}
  </section>;
}
