const storageKey = 'quant-desk.theme';

export type ThemeMode = 'light' | 'dark';

export function readTheme(): ThemeMode {
  try {
    return localStorage.getItem(storageKey) === 'light' ? 'light' : 'dark';
  } catch {
    return 'dark';
  }
}

export function applyTheme(mode: ThemeMode) {
  document.documentElement.classList.toggle('dark', mode === 'dark');
  const meta = document.querySelector('meta[name="theme-color"]');
  if (meta) meta.setAttribute('content', mode === 'dark' ? '#0B0E11' : '#F5F7FA');
  try {
    localStorage.setItem(storageKey, mode);
  } catch {
    // The current view can still switch when storage is unavailable.
  }
}

export function toggleTheme() {
  const next: ThemeMode = document.documentElement.classList.contains('dark') ? 'light' : 'dark';
  applyTheme(next);
  return next;
}
