import { createContext, memo, useContext, useEffect, useState } from 'react';
import Markdown from 'react-markdown';
import rehypeKatex from 'rehype-katex';
import remarkGfm from 'remark-gfm';
import remarkMath from 'remark-math';
import { getPreviewToken, getToken, refreshPreviewToken } from '../api';
import type { MaterialAsset } from '../api';
import { webSourceHref } from '../lib/formatters';
import { normalizeMath } from '../lib/math';
import 'katex/dist/katex.min.css';

const ASSET_REF = /^(?:\/api\/)?materials\/(\d+)\/assets\/([A-Za-z0-9._-]+)$/;

const RichAssetContext = createContext<{
  materialId?: number;
  assetsByKey?: Map<string, MaterialAsset>;
  previewToken?: string;
}>({});

function resolveMaterialAsset(src: string | undefined, materialId: number, previewToken?: string): {
  objectKey: string;
  url: string;
} | null {
  if (!src) return null;
  const trimmed = src.trim();
  const match = ASSET_REF.exec(trimmed);
  if (!match) return null;
  const [, ownerId, filename] = match;
  if (ownerId !== String(materialId) || filename.startsWith('.') || filename.includes('..')) return null;
  const objectKey = `materials/${ownerId}/assets/${filename}`;
  const query = previewToken ? `?${new URLSearchParams({ access_token: previewToken })}` : '';
  return { objectKey, url: `/api/materials/${ownerId}/assets/${encodeURIComponent(filename)}${query}` };
}

function InlineAssetImage({ src, alt }: { src?: string; alt?: string }) {
  const { materialId, assetsByKey, previewToken } = useContext(RichAssetContext);
  const [ocrOpen, setOcrOpen] = useState(false);
  const [activeToken, setActiveToken] = useState<string | undefined>(() => previewToken ?? getPreviewToken());
  const [retried, setRetried] = useState(false);
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    if (previewToken && previewToken !== activeToken) {
      setActiveToken(previewToken);
      setFailed(false);
      setRetried(false);
    }
  }, [previewToken, activeToken]);

  useEffect(() => {
    if (materialId === undefined || activeToken || !getToken()) return;
    let alive = true;
    void refreshPreviewToken().then((token) => {
      if (!alive) return;
      if (token) {
        setActiveToken(token);
        setFailed(false);
      } else {
        setFailed(true);
      }
    }).catch(() => {
      if (alive) setFailed(true);
    });
    return () => { alive = false; };
  }, [materialId, activeToken]);

  if (materialId === undefined) return null;
  const resolved = resolveMaterialAsset(src, materialId, activeToken);
  if (!resolved) return null;
  const asset = assetsByKey?.get(resolved.objectKey);
  const needsToken = Boolean(getToken()) && !activeToken;
  const ocrText = asset?.ocrText?.trim();

  function handleImageError() {
    if (!retried && getToken()) {
      setRetried(true);
      void refreshPreviewToken(activeToken).then((token) => {
        if (token && token !== activeToken) {
          setActiveToken(token);
        } else {
          setFailed(true);
        }
      }).catch(() => setFailed(true));
      return;
    }
    setFailed(true);
  }

  return <span className="rich-inline-asset">
    {needsToken && !failed
      ? <span className="rich-inline-asset-missing muted">正在加载图片…</span>
      : !failed
        ? <img className="rich-inline-image" src={resolved.url} alt={alt || asset?.filename || '材料图片'}
          loading="lazy" onError={handleImageError} />
        : <span className="rich-inline-asset-missing muted">图片加载失败：{asset?.filename ?? alt ?? resolved.objectKey}</span>}
    {ocrText && <>
      <button type="button" className="rich-inline-ocr-toggle" aria-expanded={ocrOpen}
        onClick={() => setOcrOpen((current) => !current)}>
        {ocrOpen ? '收起识别文字' : '查看识别文字'}
      </button>
      {ocrOpen && <span className="rich-inline-ocr-text">{ocrText}</span>}
    </>}
  </span>;
}

const baseComponents = {
  a: ({ href, title, children }: { href?: string; title?: string; children?: React.ReactNode }) => {
    const safeHref = href ? webSourceHref(href) : undefined;
    return safeHref
      ? <a href={safeHref} title={title} target="_blank" rel="noopener noreferrer">{children}</a>
      : <span>{children}</span>;
  },
  table: ({ children }: { children?: React.ReactNode }) =>
    <div className="rich-table" role="region" aria-label="表格" tabIndex={0}>
      <table>{children}</table>
    </div>,
};

const assetComponents = {
  ...baseComponents,
  img: InlineAssetImage,
};

const remarkPlugins = [remarkGfm, remarkMath];
const rehypePlugins: NonNullable<React.ComponentProps<typeof Markdown>['rehypePlugins']> =
  [[rehypeKatex, { trust: false, strict: 'ignore', maxExpand: 500, maxSize: 15 }]];

export default memo(function RichText({ text, className, materialId, assetsByKey, previewToken }: {
  text: string | null | undefined;
  className?: string;
  materialId?: number;
  assetsByKey?: Map<string, MaterialAsset>;
  previewToken?: string;
}) {
  if (!text?.trim()) return null;
  const content = <div className={className ? `rich-text ${className}` : 'rich-text'}>
    <Markdown skipHtml disallowedElements={materialId === undefined ? ['img'] : undefined}
      remarkPlugins={remarkPlugins} rehypePlugins={rehypePlugins}
      components={materialId === undefined ? baseComponents : assetComponents}>
      {normalizeMath(text)}
    </Markdown>
  </div>;
  if (materialId === undefined) return content;
  return <RichAssetContext.Provider value={{ materialId, assetsByKey, previewToken }}>
    {content}
  </RichAssetContext.Provider>;
});
