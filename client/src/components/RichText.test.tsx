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

it('renders indented display math inside lists without swallowing subsequent headings', () => {
  const { container } = render(<RichText text={[
    '### 5. 以太网 CSMA/CD 与最小帧长',
    '- 争用期为 \\(2\\tau\\)，最小帧长满足：',
    '  \\[',
    '  L_{\\min}=2\\tau \\cdot R',
    '  \\]',
    '- 例：\\(R=10\\text{ Mbps}\\)、\\(2\\tau=51.2\\mu s\\)，则 \\(L_{\\min}=64\\text{ B}\\)。',
    '',
    '### 6. 交换机、冲突域与 VLAN',
    '- 交换机每个端口是一个**独立冲突域**。',
  ].join('\n')} />);
  expect(container.querySelector('.katex-display math annotation')?.textContent).toBe('L_{\\min}=2\\tau \\cdot R');
  expect(screen.getByRole('heading', { name: '6. 交换机、冲突域与 VLAN' })).toBeInTheDocument();
  expect(screen.getByText('独立冲突域').tagName).toBe('STRONG');
});

it('does not render Markdown images', () => {
  const { container } = render(<RichText text="![图](https://example.org/a.png)" />);
  expect(container.querySelector('img')).not.toBeInTheDocument();
});

it('renders same-material asset images and collapsible OCR text when materialId is provided', () => {
  const assetsByKey = new Map([[
    'materials/110/assets/demo.png',
    {
      objectKey: 'materials/110/assets/demo.png',
      filename: 'demo.png',
      ocrText: 'CRC 生成多项式 G(x) = x^4 + x + 1',
      ocrStatus: 'DONE',
    },
  ]]);
  const { container } = render(<RichText
    materialId={110}
    assetsByKey={assetsByKey}
    text={[
      '![题图](materials/110/assets/demo.png)',
      '![跨材料](materials/999/assets/other.png)',
      '![外链](https://example.org/tracker.png)',
    ].join('\n\n')}
  />);
  const imgs = container.querySelectorAll('img');
  expect(imgs).toHaveLength(1);
  expect(imgs[0]).toHaveAttribute('src', '/api/materials/110/assets/demo.png');
  expect(screen.getByRole('button', { name: '查看识别文字' })).toBeInTheDocument();
});
