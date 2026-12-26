import { Pressable, StyleSheet, Text, View } from 'react-native';
import { colors, fonts, spacing } from '@/theme/tokens';

interface Props {
  title: string;
  subtitle?: string;
  leadingEmoji?: string;
  trailing?: React.ReactNode;
  showChevron?: boolean;
  onPress?: () => void;
}

export function ListRow({
  title,
  subtitle,
  leadingEmoji,
  trailing,
  showChevron = true,
  onPress,
}: Props) {
  return (
    <Pressable
      accessibilityRole={onPress ? 'button' : undefined}
      onPress={onPress}
      style={({ pressed }) => [styles.row, pressed && onPress ? styles.pressed : null]}
    >
      {leadingEmoji ? (
        <View style={styles.lead}>
          <Text style={styles.leadEmoji}>{leadingEmoji}</Text>
        </View>
      ) : null}
      <View style={styles.body}>
        <Text style={styles.title}>{title}</Text>
        {subtitle ? <Text style={styles.subtitle}>{subtitle}</Text> : null}
      </View>
      {trailing}
      {showChevron && onPress ? <Text style={styles.chevron}>›</Text> : null}
    </Pressable>
  );
}

const styles = StyleSheet.create({
  row: {
    flexDirection: 'row',
    alignItems: 'center',
    paddingVertical: spacing.lg,
    paddingHorizontal: spacing.lg,
    gap: spacing.md,
    borderBottomWidth: StyleSheet.hairlineWidth,
    borderBottomColor: colors.line,
    backgroundColor: colors.paper,
  },
  pressed: { backgroundColor: colors.mist },
  lead: {
    width: 40,
    height: 40,
    borderRadius: 12,
    backgroundColor: colors.mist,
    alignItems: 'center',
    justifyContent: 'center',
  },
  leadEmoji: { fontSize: 22 },
  body: { flex: 1 },
  title: { fontFamily: fonts.bodySemibold, fontSize: 15.5, color: colors.navyInk },
  subtitle: { fontFamily: fonts.body, fontSize: 13, color: colors.muted, marginTop: 2 },
  chevron: { fontSize: 24, color: colors.muted2 },
});
