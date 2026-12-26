import { StyleSheet, Text, View, ViewStyle } from 'react-native';
import { colors, radius, fonts } from '@/theme/tokens';

type Tone = 'emerald' | 'coral' | 'gold' | 'neutral' | 'danger' | 'warning';

interface Props {
  label: string;
  tone?: Tone;
  style?: ViewStyle;
}

const tones: Record<Tone, { bg: string; fg: string }> = {
  emerald: { bg: colors.emeraldSoft, fg: colors.emeraldDeep },
  coral: { bg: colors.coralSoft, fg: colors.coral },
  gold: { bg: colors.goldSoft, fg: '#8a6d2a' },
  neutral: { bg: colors.mist2, fg: colors.muted },
  danger: { bg: colors.dangerSoft, fg: colors.danger },
  warning: { bg: colors.warningSoft, fg: colors.warning },
};

export function Pill({ label, tone = 'emerald', style }: Props) {
  const t = tones[tone];
  return (
    <View style={[styles.pill, { backgroundColor: t.bg }, style]}>
      <Text style={[styles.text, { color: t.fg }]}>{label}</Text>
    </View>
  );
}

const styles = StyleSheet.create({
  pill: {
    alignSelf: 'flex-start',
    paddingHorizontal: 10,
    paddingVertical: 4,
    borderRadius: radius.pill,
  },
  text: {
    fontFamily: fonts.bodySemibold,
    fontSize: 11.5,
  },
});
