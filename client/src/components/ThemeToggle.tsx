import { useLayoutEffect, useState } from 'react';
import { ChevronDown, Monitor, Moon, Sun } from 'lucide-react';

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
    <select aria-label="外观主题" value={theme} onChange={(event) => {
      const next = event.target.value as Theme;
      setTheme(next);
      try {
        localStorage.setItem(themeKey, next);
      } catch {
        // Keep the selected colors for the current session.
      }
    }}>
      <option value="light">浅色</option>
      <option value="dark">深色</option>
      <option value="system">跟随系统</option>
    </select>
    <ChevronDown size={12} aria-hidden="true" className="theme-chevron" />
  </label>;
}
