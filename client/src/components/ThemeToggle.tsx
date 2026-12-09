import { useLayoutEffect, useState } from 'react';
import { Monitor, Moon, Sun } from 'lucide-react';
import { GlassSelect } from './GlassSelect';

type Theme = 'light' | 'dark' | 'system';
const themeKey = 'sujistudy.theme';
const colorPreference = '(prefers-color-scheme: dark)';

function readTheme(): Theme {
  try {
    const value = localStorage.getItem(themeKey);
    if (value === 'light' || value === 'dark') return value;
  } catch {
    // System colors also work without local storage.
  }
  return 'system';
}

export default function ThemeToggle() {
  const [theme, setTheme] = useState(readTheme);

  useLayoutEffect(() => {
    const media = window.matchMedia(colorPreference);
    const apply = () => {
      document.documentElement.dataset.theme = theme === 'system' ? (media.matches ? 'dark' : 'light') : theme;
    };
    apply();
    if (theme === 'system') {
      media.addEventListener('change', apply);
      return () => media.removeEventListener('change', apply);
    }
  }, [theme]);

  const Icon = theme === 'light' ? Sun : theme === 'dark' ? Moon : Monitor;
  return <label className="theme-toggle" title="外观主题">
    <Icon size={16} aria-hidden="true" />
    <GlassSelect
      aria-label="外观主题"
      value={theme}
      options={[
        { value: 'light', label: '浅色' },
        { value: 'dark', label: '深色' },
        { value: 'system', label: '跟随系统' },
      ]}
      onChange={(value) => {
        const next = value as Theme;
        setTheme(next);
        try {
          localStorage.setItem(themeKey, next);
        } catch {
          // Keep the selected colors for the current session.
        }
      }}
    />
  </label>;
}
