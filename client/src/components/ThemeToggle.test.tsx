import { act, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import ThemeToggle from './ThemeToggle';

afterEach(() => {
  vi.restoreAllMocks();
  localStorage.removeItem('sujistudy.theme');
  delete document.documentElement.dataset.theme;
});

it('sets and restores explicit themes and follows system changes only in system mode', () => {
  const media = Object.assign(new EventTarget(), { matches: false, media: '(prefers-color-scheme: dark)' });
  vi.spyOn(window, 'matchMedia').mockReturnValue(media as unknown as MediaQueryList);
  const { unmount } = render(<ThemeToggle />);
  const toggle = screen.getByRole('combobox', { name: '外观主题' });
  expect(toggle).toHaveValue('system');
  expect(document.documentElement).toHaveAttribute('data-theme', 'light');
  act(() => {
    media.matches = true;
    media.dispatchEvent(new Event('change'));
  });
  expect(document.documentElement).toHaveAttribute('data-theme', 'dark');
  fireEvent.change(toggle, { target: { value: 'light' } });
  expect(localStorage.getItem('sujistudy.theme')).toBe('light');
  expect(document.documentElement).toHaveAttribute('data-theme', 'light');
  act(() => media.dispatchEvent(new Event('change')));
  expect(document.documentElement).toHaveAttribute('data-theme', 'light');
  unmount();
  render(<ThemeToggle />);
  expect(screen.getByRole('combobox', { name: '外观主题' })).toHaveValue('light');
  fireEvent.change(screen.getByRole('combobox'), { target: { value: 'dark' } });
  expect(document.documentElement).toHaveAttribute('data-theme', 'dark');
});
