import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { act, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import ThemeToggle from './ThemeToggle';

const stylesheet = readFileSync(resolve('src/styles.css'), 'utf8');

function readThemeTokens(selector: string): Record<string, string> {
  const declarations = stylesheet.split(`${selector} {`)[1]?.split('}')[0];
  if (!declarations) throw new Error(`Missing CSS selector ${selector}`);
  return Object.fromEntries(Array.from(
    declarations.matchAll(/--([\w-]+):\s*([^;]+);/g),
    ([, name, value]) => [name, value.trim()],
  ));
}

function relativeLuminance(color: string) {
  const hex = color.match(/^#([\da-f]{3}|[\da-f]{6})$/i)?.[1];
  if (!hex) throw new Error(`Expected a hexadecimal color, received ${color}`);
  const digits = hex.length === 3 ? Array.from(hex, (digit) => digit.repeat(2)).join('') : hex;
  const [red, green, blue] = [0, 2, 4].map((index) => {
    const channel = Number.parseInt(digits.slice(index, index + 2), 16) / 255;
    return channel <= 0.04045 ? channel / 12.92 : ((channel + 0.055) / 1.055) ** 2.4;
  });
  return 0.2126 * red + 0.7152 * green + 0.0722 * blue;
}

afterEach(() => {
  vi.restoreAllMocks();
  localStorage.removeItem('sujistudy.theme');
  delete document.documentElement.dataset.theme;
});

it('sets and restores explicit themes and follows system changes only in system mode', () => {
  const media = Object.assign(new EventTarget(), { matches: false, media: '(prefers-color-scheme: dark)' });
  vi.spyOn(window, 'matchMedia').mockReturnValue(media as unknown as MediaQueryList);
  const { unmount } = render(<ThemeToggle />);
  const toggle = screen.getByRole('button', { name: '外观主题' });
  expect(toggle).toHaveTextContent('跟随系统');
  expect(document.documentElement).toHaveAttribute('data-theme', 'light');
  act(() => {
    media.matches = true;
    media.dispatchEvent(new Event('change'));
  });
  expect(document.documentElement).toHaveAttribute('data-theme', 'dark');
  fireEvent.click(toggle);
  fireEvent.click(screen.getByRole('option', { name: '浅色' }));
  expect(localStorage.getItem('sujistudy.theme')).toBe('light');
  expect(document.documentElement).toHaveAttribute('data-theme', 'light');
  act(() => media.dispatchEvent(new Event('change')));
  expect(document.documentElement).toHaveAttribute('data-theme', 'light');
  unmount();
  render(<ThemeToggle />);
  const restored = screen.getByRole('button', { name: '外观主题' });
  expect(restored).toHaveTextContent('浅色');
  fireEvent.click(restored);
  fireEvent.click(screen.getByRole('option', { name: '深色' }));
  expect(document.documentElement).toHaveAttribute('data-theme', 'dark');
});

it.each(['light', 'dark'])('keeps %s theme text colors at WCAG AA contrast', (theme) => {
  const lightTokens = readThemeTokens(':root');
  const tokens = theme === 'dark' ? { ...lightTokens, ...readThemeTokens(':root[data-theme="dark"]') } : lightTokens;
  const textColors = [
    ['ink', 'canvas'], ['ink', 'surface'], ['muted', 'canvas'], ['muted', 'surface'], ['muted', 'inset'],
    ['accent', 'canvas'], ['accent-strong', 'accent-soft'], ['primary-ink', 'accent'], ['primary-ink', 'accent-strong'],
    ['ok', 'ok-bg'], ['warn', 'warn-bg'], ['danger', 'danger-bg'], ['danger', 'surface'],
    ['editorial-ink', 'editorial'], ['editorial-muted', 'editorial'],
    ['light-image-ink', 'light-image-surface'], ['light-image-muted', 'light-image-surface'],
    ['light-image-danger', 'light-image-surface'],
  ];

  for (const [foreground, background] of textColors) {
    const first = relativeLuminance(tokens[foreground]);
    const second = relativeLuminance(tokens[background]);
    const contrast = (Math.max(first, second) + 0.05) / (Math.min(first, second) + 0.05);
    expect(contrast, `--${foreground} on --${background}`).toBeGreaterThanOrEqual(4.5);
  }
});
