import { Component, useEffect, useMemo, useRef, useState } from 'react';
import type { MouseEvent, ReactNode } from 'react';
import { ChevronsDown, ChevronsUp, Maximize2, ZoomIn, ZoomOut } from 'lucide-react';
import { Transformer } from 'markmap-lib';
import { Markmap } from 'markmap-view';
import type { PackView } from '../api';
import { buildPackMindmapMarkdown, parsePointAnchorId } from '../lib/markmapBuilder';

const FALLBACK_MESSAGE = '知识导图暂时无法渲染，请切换回“笔记”查看考点。';

export interface MindmapViewProps {
  pack: PackView;
  masteredIds: ReadonlySet<number>;
  onSelectPoint: (pointId: number) => void;
}

function MindmapFallback({ onRetry }: { onRetry?: () => void }) {
  return <div className="mindmap-fallback" role="alert">
    <p>{FALLBACK_MESSAGE}</p>
    {onRetry && <button type="button" onClick={onRetry}>重试</button>}
  </div>;
}

class MindmapErrorBoundary extends Component<{ children: ReactNode }, { failed: boolean }> {
  state = { failed: false };

  static getDerivedStateFromError() {
    return { failed: true };
  }

  render() {
    if (this.state.failed) {
      return <section className="mindmap-shell glass" aria-label="知识导图">
        <MindmapFallback onRetry={() => this.setState({ failed: false })} />
      </section>;
    }
    return this.props.children;
  }
}

function MindmapStage({ pack, masteredIds, onSelectPoint }: MindmapViewProps) {
  const svgRef = useRef<SVGSVGElement>(null);
  const viewRef = useRef<Markmap | null>(null);
  const disposeRef = useRef<(() => void) | null>(null);
  const [failure, setFailure] = useState<string | null>(null);
  const [reloadKey, setReloadKey] = useState(0);
  const transformer = useMemo(() => new Transformer(), []);
  const markdown = useMemo(
    () => buildPackMindmapMarkdown(pack, masteredIds),
    [masteredIds, pack],
  );
  const root = useMemo(() => transformer.transform(markdown).root, [markdown, transformer]);

  useEffect(() => {
    const svg = svgRef.current;
    if (!svg) return;
    let cancelled = false;
    let view: Markmap | null = null;
    let disposed = false;
    const dispose = () => {
      if (!view || disposed) return;
      disposed = true;
      if (viewRef.current === view) viewRef.current = null;
      try {
        view.destroy();
      } catch {
        // 清理失败时保持组件可继续切换。
      }
    };
    disposeRef.current = dispose;
    setFailure(null);

    try {
      const reduceMotion = window.matchMedia?.('(prefers-reduced-motion: reduce)').matches;
      view = new Markmap(svg, {
        autoFit: false,
        duration: reduceMotion ? 0 : 250,
        fitRatio: 0.92,
        initialExpandLevel: 2,
        maxWidth: 340,
        paddingX: 12,
        spacingHorizontal: 80,
        spacingVertical: 8,
      });
      viewRef.current = view;
      const pending = view.setData(root, { initialExpandLevel: 2 });
      void Promise.resolve(pending).then(() => {
        if (cancelled || !view || viewRef.current !== view) return;
        return view.fit();
      }).catch(() => {
        if (cancelled || !view || viewRef.current !== view) return;
        dispose();
        setFailure(FALLBACK_MESSAGE);
      });
    } catch {
      dispose();
      setFailure(FALLBACK_MESSAGE);
    }

    return () => {
      cancelled = true;
      dispose();
      if (disposeRef.current === dispose) disposeRef.current = null;
    };
  }, [reloadKey, root]);

  function handleViewFailure(view: Markmap) {
    if (viewRef.current !== view) return;
    if (viewRef.current === view) viewRef.current = null;
    disposeRef.current?.();
    setFailure(FALLBACK_MESSAGE);
  }

  function runViewAction(action: (view: Markmap) => unknown) {
    const view = viewRef.current;
    if (!view) return;
    try {
      const result = action(view);
      if (result && typeof (result as PromiseLike<unknown>).then === 'function') {
        void Promise.resolve(result).catch(() => handleViewFailure(view));
      }
    } catch {
      handleViewFailure(view);
    }
  }

  function handleCanvasClick(event: MouseEvent<HTMLDivElement>) {
    const target = event.target;
    if (!(target instanceof Element)) return;
    const anchor = target.closest('a[href]');
    if (!anchor || !event.currentTarget.contains(anchor)) return;
    const pointId = parsePointAnchorId(anchor.getAttribute('href'));
    if (pointId === null) return;
    event.preventDefault();
    event.stopPropagation();
    onSelectPoint(pointId);
  }

  function retry() {
    setFailure(null);
    setReloadKey((key) => key + 1);
  }

  return <section className="mindmap-shell glass" aria-label="知识导图">
    <div className="mindmap-toolbar" role="toolbar" aria-label="知识导图工具">
      <button type="button" onClick={() => runViewAction((view) => view.fit())}>
        <Maximize2 aria-hidden="true" size={16} />适应视图
      </button>
      <button type="button" onClick={() => runViewAction((view) => view.rescale(1.25))}>
        <ZoomIn aria-hidden="true" size={16} />放大
      </button>
      <button type="button" onClick={() => runViewAction((view) => view.rescale(0.8))}>
        <ZoomOut aria-hidden="true" size={16} />缩小
      </button>
      <button type="button" onClick={() => runViewAction(async (view) => {
        await view.setData(root, { initialExpandLevel: -1 });
        await view.fit();
      })}>
        <ChevronsUp aria-hidden="true" size={16} />展开全部
      </button>
      <button type="button" onClick={() => runViewAction(async (view) => {
        await view.setData(root, { initialExpandLevel: 2 });
        await view.fit();
      })}>
        <ChevronsDown aria-hidden="true" size={16} />收起分支
      </button>
    </div>
    <div className="mindmap-canvas" hidden={Boolean(failure)} onClick={handleCanvasClick}>
      <svg ref={svgRef} className="mindmap-svg" role="img" aria-label={`${pack.pack.title || '复习笔记'}知识导图`} />
    </div>
    {failure && <MindmapFallback onRetry={retry} />}
  </section>;
}

export default function MindmapView(props: MindmapViewProps) {
  if (props.pack.points.length === 0) {
    return <p className="muted">暂无考点，无法生成知识导图。</p>;
  }
  return <MindmapErrorBoundary>
    <MindmapStage {...props} />
  </MindmapErrorBoundary>;
}
