import { Maximize2, X } from 'lucide-react';
import { useEffect, useId, useLayoutEffect, useRef, useState } from 'react';

const fallbackWidth = 960;
const slideAspect = 9 / 16;
const maxZoomWidth = 1400;

type Previewer = { preview: (file: ArrayBuffer) => Promise<unknown>; destroy: () => void };
type SlideStatus = 'loading' | 'ready' | 'failed';

function readArrayBuffer(file: File): Promise<ArrayBuffer> {
  if (typeof file.arrayBuffer === 'function') return file.arrayBuffer();
  if (typeof FileReader === 'undefined') return Promise.reject(new Error('当前浏览器无法读取 PPTX 文件'));
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onerror = () => reject(reader.error ?? new Error('读取 PPTX 文件失败'));
    reader.onload = () => {
      const { result } = reader;
      if (result instanceof ArrayBuffer) resolve(result);
      else reject(new Error('读取 PPTX 文件失败'));
    };
    reader.readAsArrayBuffer(file);
  });
}

// 一个渲染实例对应一个容器：默认视图与放大视图各挂一份，各自在卸载时销毁。
function SlideCanvas({ file, width, label, onStatus }: {
  file: File;
  width: number;
  label: string;
  onStatus: (status: SlideStatus) => void;
}) {
  const host = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const node = host.current;
    if (!node || width <= 0) return;
    let cancelled = false;
    let previewer: Previewer | null = null;
    node.replaceChildren();
    onStatus('loading');
    // pptx-preview 依赖 echarts，体积较大，进入原样预览时才按需加载。
    void Promise.all([import('pptx-preview'), readArrayBuffer(file)]).then(async ([module, buffer]) => {
      if (cancelled) return;
      const instance = module.init(node, {
        width,
        height: Math.round(width * slideAspect),
      });
      previewer = instance;
      await instance.preview(buffer);
    }).then(() => {
      if (!cancelled) onStatus('ready');
    }).catch(() => {
      if (!cancelled) onStatus('failed');
    });
    return () => {
      cancelled = true;
      try {
        previewer?.destroy();
      } catch {
        // 部分文档会让渲染实例提前失效，这里只需要保证容器被清空。
      }
      node.replaceChildren();
    };
  }, [file, onStatus, width]);

  return <div className="preview-slide-canvas" ref={host} role="group" aria-label={label} />;
}

export default function PptxSlidePreview({ file, label }: { file: File; label: string }) {
  const viewport = useRef<HTMLDivElement>(null);
  const dialog = useRef<HTMLDialogElement>(null);
  const maximize = useRef<HTMLButtonElement>(null);
  const closeButton = useRef<HTMLButtonElement>(null);
  const [width, setWidth] = useState(0);
  const [status, setStatus] = useState<SlideStatus>('loading');
  const [zoomed, setZoomed] = useState(false);
  const [zoomWidth, setZoomWidth] = useState(0);
  const [zoomStatus, setZoomStatus] = useState<SlideStatus>('loading');
  const dialogTitle = useId();

  // 容器宽度自适应：取可视区内容盒宽度，高度按 16:9 折算。
  useEffect(() => {
    const node = viewport.current;
    if (!node) return;
    function apply(next: number) {
      const rounded = Math.round(next);
      if (rounded > 0) setWidth(rounded);
    }
    if (typeof ResizeObserver === 'function') {
      const observer = new ResizeObserver((entries) => apply(entries[0]?.contentRect.width ?? 0));
      observer.observe(node);
      return () => observer.disconnect();
    }
    apply(node.clientWidth);
    const onResize = () => apply(node.clientWidth);
    window.addEventListener('resize', onResize);
    return () => window.removeEventListener('resize', onResize);
  }, []);

  const renderWidth = width > 0 ? width : fallbackWidth;
  // 浏览器里先等宽度确定再渲染，避免用占位宽度白渲染一次大文档。
  const canRender = width > 0 || typeof ResizeObserver !== 'function';

  useLayoutEffect(() => {
    if (!zoomed) return;
    const node = dialog.current;
    if (!node) return;
    node.showModal();
    closeButton.current?.focus({ preventScroll: true });
    // 放大视图按视口宽度重排，上限 1400px，两侧各留 1rem。
    function apply() {
      setZoomWidth(Math.max(320, Math.min(window.innerWidth - 32, maxZoomWidth)));
    }
    apply();
    window.addEventListener('resize', apply);
    return () => {
      window.removeEventListener('resize', apply);
      if (node.open) node.close();
    };
  }, [zoomed]);

  function closeZoom() {
    dialog.current?.close();
    setZoomed(false);
    maximize.current?.focus({ preventScroll: true });
  }

  return <div className="preview-slide" role="region" aria-label="PPTX 原样预览"
    aria-busy={status === 'loading'} data-status={status}>
    <div className="preview-slide-toolbar">
      <button type="button" ref={maximize} aria-haspopup="dialog" aria-label="放大查看 PPTX"
        onClick={() => setZoomed(true)}>
        <Maximize2 aria-hidden="true" /> 放大
      </button>
    </div>
    <div className="preview-slide-viewport" ref={viewport}>
      <SlideCanvas file={file} width={canRender ? renderWidth : 0} label={label} onStatus={setStatus} />
    </div>
    {status === 'loading' && <p className="muted" role="status">正在渲染 PPTX 原样预览…</p>}
    {status === 'failed' && <p className="error" role="alert">PPTX 原样预览渲染失败。</p>}
    {zoomed && <dialog className="preview-lightbox preview-slide-lightbox" ref={dialog}
      aria-labelledby={dialogTitle}
      onCancel={(event) => { event.preventDefault(); closeZoom(); }}>
      <header className="preview-lightbox-header">
        <h2 id={dialogTitle}>放大查看 PPTX</h2>
        <button type="button" ref={closeButton} aria-label="关闭放大预览" onClick={closeZoom}>
          <X aria-hidden="true" />
        </button>
      </header>
      <div className="preview-slide-viewport preview-slide-viewport-zoom">
        <SlideCanvas file={file} width={zoomWidth} label={label} onStatus={setZoomStatus} />
      </div>
      {zoomStatus === 'loading' && <p className="muted" role="status">正在渲染 PPTX 原样预览…</p>}
      {zoomStatus === 'failed' && <p className="error" role="alert">PPTX 原样预览渲染失败。</p>}
    </dialog>}
  </div>;
}
