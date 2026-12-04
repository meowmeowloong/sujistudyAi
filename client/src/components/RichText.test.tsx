import { render, screen } from '@testing-library/react';
import { expect, it } from 'vitest';
import RichText from './RichText';

it('renders headings, lists, code, GFM tables and inline and display math', () => {
  const { container } = render(<RichText text={[
    '## 公式与结论', '', '- **结论**含行内 `code`。', '', '已知 \\(x^2\\)。', '',
    '| 项 | 值 |', '| --- | --- |', '| A | $y$ |', '',
    '$$ x+y $$', '', '```text', 'print(1)', '```',
  ].join('\n')} />);
  expect(screen.getByRole('heading', { name: '公式与结论' })).toBeInTheDocument();
  expect(screen.getByRole('listitem')).toHaveTextContent('结论');
  expect(screen.getByRole('table')).toHaveTextContent('值');
  expect(container.querySelector('pre code')).toHaveTextContent('print(1)');
  expect(container.querySelector('p .katex')).toBeInTheDocument();
  expect(container.querySelector('.katex-display math annotation')?.textContent).toBe('x+y');
});

it('ignores injected HTML, unsafe links and untrusted KaTeX HTML commands', () => {
  const { container } = render(<RichText text={[
    '<img src="bad" onerror="alert(1)">', '',
    '[不安全](javascript:void%280%29) 与 [帮助](https://example.org/)', '',
    '$\\htmlId{unexpected}{x}$',
  ].join('\n')} />);
  expect(container.querySelector('img,[onerror],[id="unexpected"]')).not.toBeInTheDocument();
  expect(screen.getByText('不安全')).not.toHaveAttribute('href');
  const link = screen.getByRole('link', { name: '帮助' });
  expect(link).toHaveAttribute('href', 'https://example.org/');
  expect(link).toHaveAttribute('target', '_blank');
  expect(link).toHaveAttribute('rel', 'noopener noreferrer');
});

it('renders mailto, relative and protocol-relative links as text', () => {
  render(<RichText text="[邮件](mailto:help@example.org) 与 [相对地址](./help) 与 [省略协议](//example.org/help)" />);
  expect(screen.getByText('邮件')).not.toHaveAttribute('href');
  expect(screen.getByText('相对地址')).not.toHaveAttribute('href');
  expect(screen.getByText('省略协议')).not.toHaveAttribute('href');
});

it('does not render Markdown images', () => {
  const { container } = render(<RichText text="![图](https://example.org/a.png)" />);
  expect(container.querySelector('img')).not.toBeInTheDocument();
});
