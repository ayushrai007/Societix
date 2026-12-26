import { StyleSheet, TextStyle } from 'react-native';
import { colors, fonts } from './tokens';

/**
 * Shared typography scale. Display headings use Sora; body uses Inter.
 * Letter-spacing on headings matches the prototype (-0.02em ≈ fontSize * -0.02).
 */
export const type = StyleSheet.create({
  h1: {
    fontFamily: fonts.display,
    fontSize: 32,
    lineHeight: 36,
    letterSpacing: -0.6,
    color: colors.navy,
  },
  h2: {
    fontFamily: fonts.display,
    fontSize: 24,
    lineHeight: 28,
    letterSpacing: -0.5,
    color: colors.navy,
  },
  h3: {
    fontFamily: fonts.displaySemibold,
    fontSize: 19,
    lineHeight: 24,
    letterSpacing: -0.4,
    color: colors.navy,
  },
  title: {
    fontFamily: fonts.bodySemibold,
    fontSize: 16,
    lineHeight: 22,
    color: colors.text,
  },
  body: {
    fontFamily: fonts.body,
    fontSize: 15,
    lineHeight: 21,
    color: colors.text,
  },
  bodyMuted: {
    fontFamily: fonts.body,
    fontSize: 15,
    lineHeight: 21,
    color: colors.textMuted,
  },
  small: {
    fontFamily: fonts.bodyMedium,
    fontSize: 13,
    lineHeight: 18,
    color: colors.textMuted,
  },
  eyebrow: {
    fontFamily: fonts.bodyBold,
    fontSize: 11.5,
    lineHeight: 14,
    letterSpacing: 0.8,
    textTransform: 'uppercase',
    color: colors.emeraldDeep,
  } as TextStyle,
  label: {
    fontFamily: fonts.bodySemibold,
    fontSize: 14,
    lineHeight: 18,
    color: colors.text,
  },
});
