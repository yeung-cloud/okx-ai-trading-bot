import { defaultTheme } from 'react-admin';
import type { RaThemeOptions } from 'react-admin';

const baseTypography = {
  ...defaultTheme.typography,
  fontFamily: '"IBM Plex Sans", "Noto Sans SC", "PingFang SC", "Microsoft YaHei", sans-serif',
  button: { textTransform: 'none' as const, fontWeight: 500 },
};

const baseComponents = {
  MuiCssBaseline: {
    styleOverrides: {
      body: {
        margin: 0,
        backgroundColor: 'var(--bg)',
        color: 'var(--text)',
        fontFamily: '"IBM Plex Sans", "Noto Sans SC", "PingFang SC", "Microsoft YaHei", sans-serif',
      },
    },
  },
};

export const darkTheme: RaThemeOptions = {
  ...defaultTheme,
  palette: {
    mode: 'dark',
    primary: { main: '#2F81F7', contrastText: '#FFFFFF' },
    secondary: { main: '#848E9C' },
    success: { main: '#0ECB81' },
    warning: { main: '#F0B90B' },
    error: { main: '#F6465D' },
    background: { default: '#0B0E11', paper: '#12161C' },
    text: { primary: '#EAECEF', secondary: '#848E9C' },
    divider: 'rgba(255, 255, 255, 0.08)',
  },
  typography: baseTypography,
  components: baseComponents,
};

export const lightTheme: RaThemeOptions = {
  ...defaultTheme,
  palette: {
    mode: 'light',
    primary: { main: '#1D6FF2', contrastText: '#FFFFFF' },
    secondary: { main: '#5B6678' },
    success: { main: '#0BA36A' },
    warning: { main: '#C98A00' },
    error: { main: '#D9304F' },
    background: { default: '#F5F7FA', paper: '#FFFFFF' },
    text: { primary: '#111827', secondary: '#5B6678' },
    divider: 'rgba(17, 24, 39, 0.08)',
  },
  typography: baseTypography,
  components: baseComponents,
};

export const theme: RaThemeOptions = darkTheme;
