import { memo } from 'react';
import Markdown from 'react-markdown';
import rehypeKatex from 'rehype-katex';
import remarkGfm from 'remark-gfm';
import remarkMath from 'remark-math';
import { webSourceHref } from '../lib/formatters';
import { normalizeMath } from '../lib/math';
import 'katex/dist/katex.min.css';

const components = {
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

const remarkPlugins = [remarkGfm, remarkMath];
const rehypePlugins: NonNullable<React.ComponentProps<typeof Markdown>['rehypePlugins']> =
  [[rehypeKatex, { trust: false, strict: 'ignore', maxExpand: 500, maxSize: 15 }]];

export default memo(function RichText({ text, className }: { text: string | null | undefined; className?: string }) {
  if (!text?.trim()) return null;
  return <div className={className ? `rich-text ${className}` : 'rich-text'}>
    <Markdown skipHtml disallowedElements={['img']} remarkPlugins={remarkPlugins} rehypePlugins={rehypePlugins}
      components={components}>
      {normalizeMath(text)}
    </Markdown>
  </div>;
});
