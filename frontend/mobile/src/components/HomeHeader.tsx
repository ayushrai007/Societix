import { Pressable, StyleSheet, Text, View } from 'react-native';
import { useSafeAreaInsets } from 'react-native-safe-area-context';
import { colors, fonts, spacing } from '@/theme/tokens';
import { Avatar } from './Avatar';

interface Props {
  flatCode: string;
  onProfile?: () => void;
}

/** The home top bar: avatar + flat code dropdown, search + notifications. */
export function HomeHeader({ flatCode, onProfile }: Props) {
  const insets = useSafeAreaInsets();
  return (
    <View style={[styles.wrap, { paddingTop: insets.top + spacing.sm }]}>
      <Pressable style={styles.left} onPress={onProfile} accessibilityRole="button">
        <Avatar size={40} glyph="👤" tint={colors.paper} style={styles.avatarRing} />
        <Text style={styles.flat}>{flatCode}</Text>
        <Text style={styles.caret}>⌄</Text>
      </Pressable>
      <View style={styles.right}>
        <Text style={styles.icon}>🔍</Text>
        <Text style={styles.icon}>🔔</Text>
      </View>
    </View>
  );
}

const styles = StyleSheet.create({
  wrap: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    paddingHorizontal: spacing.lg,
    paddingBottom: spacing.sm,
    backgroundColor: colors.mist,
  },
  left: { flexDirection: 'row', alignItems: 'center', gap: 8 },
  avatarRing: { borderWidth: 2, borderColor: colors.line },
  flat: { fontFamily: fonts.bodySemibold, fontSize: 18, color: colors.navyInk },
  caret: { fontSize: 18, color: colors.muted, marginTop: -4 },
  right: { flexDirection: 'row', alignItems: 'center', gap: 16 },
  icon: { fontSize: 20 },
});
