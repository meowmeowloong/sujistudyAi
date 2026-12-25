import { describe, expect, it } from 'vitest';
import { normalizeMath } from './math';

describe('normalizeMath', () => {
  it('normalizes inline LaTeX and conventional display delimiters', () => {
    expect(normalizeMath(String.raw`已知 \(a^2+b^2=c^2\)。`)).toBe('已知 $a^2+b^2=c^2$。');
    expect(normalizeMath(String.raw`\[ \sum_{n=1}^N n \]`)).toBe('$$\n\\sum_{n=1}^N n\n$$');
    expect(normalizeMath('$$ x^2 $$')).toBe('$$\nx^2\n$$');
    expect(normalizeMath('$$\nx+1\n$$')).toBe('$$\nx+1\n$$');
  });

  it('preserves leading indentation for display math inside list items', () => {
    const input = '- 最小帧长满足：\n  \\[\n  L_{\\min}=2\\tau \\cdot R\n  \\]\n- 例：\\(R=10\\text{ Mbps}\\)。';
    expect(normalizeMath(input)).toBe(
      '- 最小帧长满足：\n  $$\n  L_{\\min}=2\\tau \\cdot R\n  $$\n- 例：$R=10\\text{ Mbps}$。',
    );
  });

  it('leaves code, escaped delimiters, and unmatched delimiters alone', () => {
    const code = '示例 `` \\(x\\) ``。\n```txt\n\\[x\\] $$ y $$\n```';
    const escaped = String.raw`\\(转义文本\\) 与 \(未闭合`;
    expect(normalizeMath(code)).toBe(code);
    expect(normalizeMath(escaped)).toBe(escaped);
    expect(normalizeMath(String.raw`原有 $x+y$。`)).toBe('原有 $x+y$。');
  });
});
