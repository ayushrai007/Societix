import { StyleSheet, Text, View } from 'react-native';
import { colors, fonts, spacing } from '@/theme/tokens';
import { Button } from './Button';

interface Props {
  emoji: string;
  title: string;
  message?: string;
  ctaLabel?: string;
  onCta?: () => void;
}

/**
 * Centered empty state: a big emoji "illustration", a title, supporting copy,
 * and an optional CTA. Used by Dues ("All Clear! No Dues"), Amenities,
 * Gate Passes, etc.
 */
export function EmptyState({ emoji, title, message, ctaLabel, onCta }: Props) {
  return (
    <View style={styles.wrap}>
      <View style={styles.art}>
        <Text style={styles.emoji}>{emoji}</Text>
      </View>
      <Text style={styles.title}>{title}</Text>
      {message ? <Text style={styles.message}>{message}</Text> : null}
      {ctaLabel ? (
        <Button label={ctaLabel} onPress={onCta} fullWidth={false} style={styles.cta} />
      ) : null}
    </View>
  );
}

const styles = StyleSheet.create({
  wrap: {
    flex: 1,
    alignItems: 'center',
    justifyContent: 'center',
    paddingHorizontal: spacing['3xl'],
    paddingVertical: spacing['4xl'],
  },
  art: {
    width: 128,
    height: 128,
    borderRadius: 64,
    backgroundColor: colors.mist2,
    alignItems: 'center',
    justifyContent: 'center',
    marginBottom: spacing.xl,
  },
  emoji: { fontSize: 60 },
  title: {
    fontFamily: fonts.bodyBold,
    fontSize: 20,
    color: colors.navyInk,
    textAlign: 'center',
  },
  message: {
    marginTop: spacing.sm,
    fontFamily: fonts.body,
    fontSize: 15,
    lineHeight: 21,
    color: colors.muted,
    textAlign: 'center',
  },
  cta: { marginTop: spacing.xl, paddingHorizontal: 40 },
});
