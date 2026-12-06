import { ChevronLeft, ChevronRight, Maximize2, X } from 'lucide-react';
import { useEffect, useId, useLayoutEffect, useRef, useState } from 'react';
import { getMaterial } from '../api';
import { useMaterialPreview } from '../lib/useMaterialPreview';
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
  const [zoomed, setZoomed] = useState(false);
  const heading = useRef<HTMLHeadingElement>(null);
  const thumbnail = useRef<HTMLButtonElement>(null);
  const lightbox = useRef<HTMLDialogElement>(null);
  const closeButton = useRef<HTMLButtonElement>(null);
  const lightboxTitle = useId();
  const { src, failed, retry } = useMaterialPreview(materialId, page);

  useEffect(() => {
    const controller = new AbortController();
    void getMaterial(materialId, controller.signal).then((material) => {
      if (controller.signal.aborted) return;
      setMaterialTitle(material.title);
      const count = material.pageCount;
      if (typeof count === 'number' && Number.isSafeInteger(count) && count > 0) setPageCount(count);
    }).catch(() => {
      // The cited image can still be opened when the total page count is unavailable.
    });
    return () => controller.abort();
  }, [materialId]);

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
  const imageError = <div className="preview-page-error">
    <p className="error" role="alert">第 {page} 页图片加载失败。</p>
    {page === initialPage && snippet !== undefined && <RichText text={snippet || '暂无证据摘录'} />}
  </div>;
  const loading = <p className="muted" role="status">正在加载第 {page} 页图片…</p>;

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
