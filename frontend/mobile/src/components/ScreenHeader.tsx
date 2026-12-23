import { Pressable, StyleSheet, Text, View } from 'react-native';
import { useRouter } from 'expo-router';
import { useSafeAreaInsets } from 'react-native-safe-area-context';
import { colors, fonts, spacing } from '@/theme/tokens';

interface Props {
  title: string;
  onBack?: () => void;
  right?: React.ReactNode;
  centered?: boolean;
}

export function ScreenHeader({ title, onBack, right, centered = true }: Props) {
  const router = useRouter();
  const insets = useSafeAreaInsets();
  const back = onBack ?? (() => router.back());

  return (
    <View style={[styles.header, { paddingTop: insets.top + spacing.sm }]}>
      <Pressable
        accessibilityRole="button"
        accessibilityLabel="Go back"
        hitSlop={12}
        onPress={back}
        style={styles.backBtn}
      >
        <Text style={styles.chevron}>‹</Text>
      </Pressable>
      <Text style={[styles.title, centered && styles.titleCentered]} numberOfLines={1}>
        {title}
      </Text>
      <View style={styles.right}>{right}</View>
    </View>
  );
}

const styles = StyleSheet.create({
  header: {
    flexDirection: 'row',
    alignItems: 'center',
    paddingHorizontal: spacing.lg,
    paddingBottom: spacing.md,
    backgroundColor: colors.paper,
    borderBottomWidth: StyleSheet.hairlineWidth,
    borderBottomColor: colors.line,
  },
  backBtn: { width: 36, height: 36, justifyContent: 'center' },
  chevron: { fontSize: 34, lineHeight: 36, color: colors.navyInk, marginTop: -4 },
  title: {
    flex: 1,
    fontFamily: fonts.bodyBold,
    fontSize: 19,
    color: colors.navyInk,
  },
  titleCentered: { textAlign: 'center' },
  right: { minWidth: 36, alignItems: 'flex-end' },
});
