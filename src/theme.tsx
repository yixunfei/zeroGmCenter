import { createContext, useContext, useEffect, useMemo, useState, type ReactNode } from 'react';
import { useAuth } from './auth';
import { apiClient } from './apiClient';

export type ThemeConfig = {
  schemaVersion: number;
  displayName: string;
  logoUrl?: string;
  lightLogoUrl?: string;
  faviconUrl?: string;
  primaryColor: string;
  secondaryColor: string;
  fontFamily: string;
  density: 'compact' | 'comfortable';
  loginTitle: string;
  loginSubtitle: string;
  navigation: string[];
};

export const DEFAULT_THEME: ThemeConfig = {
  schemaVersion: 1,
  displayName: 'GM Console',
  primaryColor: '#5274F6',
  secondaryColor: '#152344',
  fontFamily: 'system',
  density: 'comfortable',
  loginTitle: '欢迎回来',
  loginSubtitle: '运营管理平台',
  navigation: [
    'dashboard',
    'players',
    'support-tickets',
    'users',
    'tasks',
    'scheduled-jobs',
    'approvals',
    'export-approvals',
    'mails',
    'announcements',
    'redeem-codes',
    'regions',
    'data-mutations',
    'audit',
    'connections',
    'secrets',
    'data-sources',
    'sdk-integrations',
    'api-definitions',
    'api-parameters',
    'module-bindings',
    'pages',
    'analytics',
    'platform',
    'resource',
    'query',
    'command',
    'export',
    'workflow',
    'connector',
    'security',
  ],
};

const NAVIGATION = new Set(DEFAULT_THEME.navigation);
const COLOR = /^#[0-9a-f]{6}([0-9a-f]{2})?$/i;

export function sanitizeTheme(value: unknown): ThemeConfig {
  const raw = (value && typeof value === 'object' ? value : {}) as Record<string, unknown>;
  const color = (candidate: unknown, fallback: string) =>
    typeof candidate === 'string' && COLOR.test(candidate) ? candidate : fallback;
  const asset = (candidate: unknown) =>
    typeof candidate === 'string' &&
    candidate.length <= 500 &&
    (candidate.startsWith('/assets/') || candidate.startsWith('https://'))
      ? candidate
      : undefined;
  return {
    ...DEFAULT_THEME,
    displayName: typeof raw.displayName === 'string' ? raw.displayName.slice(0, 120) : DEFAULT_THEME.displayName,
    logoUrl: asset(raw.logoUrl),
    lightLogoUrl: asset(raw.lightLogoUrl),
    faviconUrl: asset(raw.faviconUrl),
    primaryColor: color(raw.primaryColor, DEFAULT_THEME.primaryColor),
    secondaryColor: color(raw.secondaryColor, DEFAULT_THEME.secondaryColor),
    fontFamily: ['system', 'Inter', 'Noto Sans SC', 'DM Sans'].includes(String(raw.fontFamily))
      ? String(raw.fontFamily)
      : DEFAULT_THEME.fontFamily,
    density: raw.density === 'compact' ? 'compact' : DEFAULT_THEME.density,
    loginTitle: typeof raw.loginTitle === 'string' ? raw.loginTitle.slice(0, 160) : DEFAULT_THEME.loginTitle,
    loginSubtitle:
      typeof raw.loginSubtitle === 'string' ? raw.loginSubtitle.slice(0, 300) : DEFAULT_THEME.loginSubtitle,
    navigation: Array.isArray(raw.navigation)
      ? raw.navigation.filter((item) => typeof item === 'string' && NAVIGATION.has(item)).slice(0, NAVIGATION.size)
      : DEFAULT_THEME.navigation,
  };
}

function applyTheme(theme: ThemeConfig) {
  const root = document.documentElement;
  root.style.setProperty('--theme-primary', theme.primaryColor);
  root.style.setProperty('--theme-secondary', theme.secondaryColor);
  root.style.setProperty('--theme-font', theme.fontFamily === 'system' ? 'system-ui, sans-serif' : theme.fontFamily);
  root.dataset.density = theme.density;
  document.title = theme.displayName;
  if (theme.faviconUrl) {
    let link = document.querySelector<HTMLLinkElement>('link[rel="icon"]');
    if (!link) {
      link = document.createElement('link');
      link.rel = 'icon';
      document.head.appendChild(link);
    }
    link.href = theme.faviconUrl;
  } else document.querySelector('link[rel="icon"]')?.remove();
}

const ThemeContext = createContext<ThemeConfig>(DEFAULT_THEME);
export function ThemeProvider({ children }: { children: ReactNode }) {
  const { user, loading } = useAuth();
  const [theme, setTheme] = useState(DEFAULT_THEME);
  useEffect(() => {
    let active = true;
    setTheme(DEFAULT_THEME);
    applyTheme(DEFAULT_THEME);
    if (!loading && user) {
      apiClient<{ data?: unknown }>('/api/branding')
        .then((response) => {
          if (!active) return;
          const next = sanitizeTheme(response?.data);
          setTheme(next);
          applyTheme(next);
        })
        .catch(() => {});
    }
    return () => {
      active = false;
    };
  }, [loading, user]);
  const value = useMemo(() => theme, [theme]);
  return <ThemeContext.Provider value={value}>{children}</ThemeContext.Provider>;
}
export function useTheme() {
  return useContext(ThemeContext);
}
