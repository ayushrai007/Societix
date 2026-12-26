import { StyleSheet, Text, View } from 'react-native';
import { colors, fonts, spacing } from '@/theme/tokens';

interface Props {
  title: string;
  action?: React.ReactNode;
  style?: object;
}

export function SectionLabel({ title, action, style }: Props) {
  return (
    <View style={[styles.row, style]}>
      <Text style={styles.label}>{title}</Text>
      {action}
    </View>
  );
}

const styles = StyleSheet.create({
  row: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    marginBottom: spacing.md,
    marginTop: spacing.xl,
  },
  label: {
    fontFamily: fonts.bodyBold,
    fontSize: 12.5,
    letterSpacing: 0.8,
    textTransform: 'uppercase',
    color: colors.muted2,
  },
});
