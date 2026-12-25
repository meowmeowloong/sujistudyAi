// @vitest-environment jsdom
import '@testing-library/jest-dom/vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { PackView } from '../api';
import MindmapView from './MindmapView';

type MockMethod = ReturnType<typeof vi.fn>;

interface MockMarkmapInstance {
  svg: Element;
  options: Record<string, unknown>;
  setData: MockMethod;
  fit: MockMethod;
  rescale: MockMethod;
  destroy: MockMethod;
}

interface TransformedNode {
  content: string;
  payload?: { tag?: unknown };
  children: TransformedNode[];
}

const { mockState } = vi.hoisted(() => ({
  mockState: {
    instances: [] as MockMarkmapInstance[],
    throwOnConstruct: false,
  },
}));

vi.mock('markmap-view', () => {
  class MockMarkmap {
    svg: Element;
    options: Record<string, unknown>;
    setData: MockMethod;
    fit: MockMethod;
    rescale: MockMethod;
    destroy: MockMethod;

    constructor(svg: Element, options: Record<string, unknown> = {}) {
      if (mockState.throwOnConstruct) throw new Error('markmap unavailable');
      this.svg = svg;
      this.options = options;
      this.setData = vi.fn(async () => {
        this.svg.querySelectorAll('[data-mock-node]').forEach((node) => node.remove());
        const point = document.createElement('a');
        point.setAttribute('href', '#point-12');
        point.setAttribute('data-mock-node', '');
        point.textContent = 'HTTP 缓存';
        this.svg.appendChild(point);
        const other = document.createElement('a');
        other.setAttribute('href', '#other');
        other.setAttribute('data-mock-node', '');
        other.textContent = '其他链接';
        this.svg.appendChild(other);
      });
      this.fit = vi.fn(async () => {});
      this.rescale = vi.fn(async () => {});
      this.destroy = vi.fn(() => {
        this.svg.replaceChildren();
      });
      mockState.instances.push(this);
    }
  }
  return { Markmap: MockMarkmap };
});

const pack: PackView = {
  pack: { id: 1, runId: 'run-1', title: '计算机网络', status: 'DONE', structureJson: null },
  points: [
    {
      point: {
        id: 12, packId: 1, section: '应用层', pointName: 'HTTP 缓存',
        conclusion: '减少重复传输。', status: 'PENDING_CONFIRM', orderIndex: 1,
      },
      evidences: [],
    },
  ],
  quickRefs: [],
  contrasts: [],
  supplements: [],
};

const toolbarButtons = ['适应视图', '放大', '缩小', '展开全部', '收起分支'];

beforeEach(() => {
  vi.clearAllMocks();
  mockState.instances.length = 0;
  mockState.throwOnConstruct = false;
});

afterEach(() => {
  mockState.instances.length = 0;
  mockState.throwOnConstruct = false;
});

describe('MindmapView', () => {
  it('没有考点时展示空状态', () => {
    const { container } = render(<MindmapView pack={{ ...pack, points: [] }}
      masteredIds={new Set()} onSelectPoint={vi.fn()} />);
    expect(screen.getByText('暂无考点，无法生成知识导图。')).toBeVisible();
    expect(container.querySelector('svg.mindmap-svg')).toBeNull();
    expect(mockState.instances).toHaveLength(0);
  });

  it('用 Transformer 生成根节点并初始化 Markmap', async () => {
    render(<MindmapView pack={pack}
      masteredIds={new Set()} onSelectPoint={vi.fn()} />);
    await waitFor(() => expect(mockState.instances).toHaveLength(1));
    const view = mockState.instances[0];

    expect(view.svg).toBe(screen.getByRole('img', { name: '计算机网络知识导图' }));
    expect(view.options.initialExpandLevel).toBe(2);
    for (const name of toolbarButtons) {
      expect(screen.getByRole('button', { name })).toBeVisible();
    }

    const root = view.setData.mock.calls[0][0] as TransformedNode;
    expect(root.payload?.tag).toBe('h1');
    expect(root.children).toHaveLength(1);
    expect(root.children[0].payload?.tag).toBe('h2');
    expect(root.children[0].children[0].payload?.tag).toBe('h3');
    expect(root.children[0].children[0].content).toContain('href="#point-12"');
    expect(view.setData).toHaveBeenCalledWith(root, { initialExpandLevel: 2 });
    await waitFor(() => expect(view.fit).toHaveBeenCalledTimes(1));
  });

  it('工具栏按钮调用适应、缩放、展开与收起方法', async () => {
    render(<MindmapView pack={pack} masteredIds={new Set()} onSelectPoint={vi.fn()} />);
    await waitFor(() => expect(mockState.instances).toHaveLength(1));
    const view = mockState.instances[0];
    await waitFor(() => expect(view.fit).toHaveBeenCalledTimes(1));
    const root = view.setData.mock.calls[0][0];
    view.fit.mockClear();
    view.rescale.mockClear();
    view.setData.mockClear();

    fireEvent.click(screen.getByRole('button', { name: '适应视图' }));
    expect(view.fit).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole('button', { name: '放大' }));
    expect(view.rescale).toHaveBeenLastCalledWith(1.25);
    fireEvent.click(screen.getByRole('button', { name: '缩小' }));
    expect(view.rescale).toHaveBeenLastCalledWith(0.8);

    fireEvent.click(screen.getByRole('button', { name: '展开全部' }));
    await waitFor(() => expect(view.setData).toHaveBeenCalledWith(root, { initialExpandLevel: -1 }));
    await waitFor(() => expect(view.fit).toHaveBeenCalledTimes(2));

    view.setData.mockClear();
    view.fit.mockClear();
    fireEvent.click(screen.getByRole('button', { name: '收起分支' }));
    await waitFor(() => expect(view.setData).toHaveBeenCalledWith(root, { initialExpandLevel: 2 }));
    await waitFor(() => expect(view.fit).toHaveBeenCalledTimes(1));
  });

  it('委托点击考点锚点并通知选择，卸载时销毁 Markmap', async () => {
    const onSelectPoint = vi.fn();
    const { container, unmount } = render(<MindmapView pack={pack}
      masteredIds={new Set()} onSelectPoint={onSelectPoint} />);
    await waitFor(() => expect(mockState.instances).toHaveLength(1));

    const pointLink = container.querySelector('a[href="#point-12"]');
    expect(pointLink).toHaveTextContent('HTTP 缓存');
    fireEvent.click(pointLink!);
    expect(onSelectPoint).toHaveBeenCalledTimes(1);
    expect(onSelectPoint).toHaveBeenCalledWith(12);

    const otherLink = container.querySelector('a[href="#other"]');
    fireEvent.click(otherLink!);
    expect(onSelectPoint).toHaveBeenCalledTimes(1);

    unmount();
    expect(mockState.instances[0].destroy).toHaveBeenCalledTimes(1);
  });

  it('Markmap 构造失败时展示兜底提示且不崩溃', () => {
    mockState.throwOnConstruct = true;
    render(<MindmapView pack={pack} masteredIds={new Set()} onSelectPoint={vi.fn()} />);
    const alert = screen.getByRole('alert');
    expect(alert).toHaveTextContent('知识导图暂时无法渲染，请切换回“笔记”查看考点。');
    expect(screen.getByRole('button', { name: '重试' })).toBeVisible();
  });
});
