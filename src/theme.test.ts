import { expect, it } from 'vitest';
import { DEFAULT_THEME, sanitizeTheme } from './theme';

it('makes export approvals and support tickets reachable through default and configured navigation', () => {
  expect(DEFAULT_THEME.navigation).toContain('export-approvals');
  expect(DEFAULT_THEME.navigation).toContain('support-tickets');
  expect(sanitizeTheme({ navigation: ['export-approvals', 'support-tickets', 'security'] }).navigation).toEqual([
    'export-approvals',
    'support-tickets',
    'security',
  ]);
  expect(sanitizeTheme({ navigation: DEFAULT_THEME.navigation }).navigation).toEqual(DEFAULT_THEME.navigation);
});

it('preserves an intentionally restricted custom menu', () => {
  expect(sanitizeTheme({ navigation: ['players'] }).navigation).toEqual(['players']);
});
