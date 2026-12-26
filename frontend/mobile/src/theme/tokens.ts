/**
 * Societix design tokens — lifted verbatim from the prototype `styles.css`
 * and the frontend-architecture spec (docs/archive/06-frontend-architecture.md §2.1).
 * Navy + emerald brand, gold accent, plus a coral accent used by the reference
 * resident app for the FAB and the active bottom tab.
 */

export const palette = {
  navy: '#0f1c3f',
  navyDeep: '#0a1430',
  navyInk: '#15224a',

  emerald: '#0f9d6b',
  emeraldDeep: '#0b7d54',
  emeraldSoft: '#e6f6ef',

  gold: '#c7a763',
  goldSoft: '#f6efdd',

  // Secondary accent from the reference app (FAB, active tab, some action icons).
  coral: '#ef4444',
  coralSoft: '#fdecec',

  paper: '#ffffff',
  mist: '#f5f7fb',
  mist2: '#eef2f9',

  line: '#e4e8f0',
  lineStrong: '#d4dae6',

  muted: '#5b6678',
  muted2: '#8591a5',

  danger: '#c0392b',
  dangerSoft: '#fcecea',

  warning: '#b7791f',
  warningSoft: '#fdf3e0',

  success: '#0f9d6b',
} as const;

export const colors = {
  ...palette,
  // Semantic aliases
  brand: palette.navy,
  primary: palette.emerald,
  primaryHover: palette.emeraldDeep,
  accent: palette.coral,
  bg: palette.mist,
  surface: palette.paper,
  text: palette.navyInk,
  textMuted: palette.muted,
  textFaint: palette.muted2,
  border: palette.line,
} as const;

export const spacing = {
  xs: 4,
  sm: 8,
  md: 12,
  lg: 16,
  xl: 20,
  '2xl': 24,
  '3xl': 32,
  '4xl': 40,
} as const;

export const radius = {
  sm: 10,
  md: 14,
  lg: 18,
  xl: 26,
  pill: 999,
} as const;

/**
 * Cross-platform shadows mapped from the CSS `--shadow-*` values.
 * iOS reads shadow*, Android reads elevation, web reads boxShadow (RN Web).
 */
export const shadow = {
  sm: {
    shadowColor: palette.navy,
    shadowOffset: { width: 0, height: 1 },
    shadowOpacity: 0.06,
    shadowRadius: 3,
    elevation: 1,
  },
  md: {
    shadowColor: palette.navy,
    shadowOffset: { width: 0, height: 10 },
    shadowOpacity: 0.12,
    shadowRadius: 20,
    elevation: 4,
  },
  lg: {
    shadowColor: palette.navy,
    shadowOffset: { width: 0, height: 20 },
    shadowOpacity: 0.18,
    shadowRadius: 36,
    elevation: 10,
  },
} as const;

export const fonts = {
  display: 'Sora_700Bold',
  displaySemibold: 'Sora_600SemiBold',
  body: 'Inter_400Regular',
  bodyMedium: 'Inter_500Medium',
  bodySemibold: 'Inter_600SemiBold',
  bodyBold: 'Inter_700Bold',
} as const;

export const BRAND_TAGLINE = 'The society that runs itself.';

export type Palette = typeof palette;
export type Spacing = keyof typeof spacing;
export type Radius = keyof typeof radius;
