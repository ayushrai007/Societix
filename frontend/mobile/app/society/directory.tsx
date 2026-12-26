import { StyleSheet, Text, View } from 'react-native';
import { ScreenHeader, Card, ListRow } from '@/components';
import { colors, fonts, spacing } from '@/theme/tokens';

const SECTIONS = [
  { emoji: '🏢', label: 'Resident Directory' },
  { emoji: '🧑‍🔧', label: 'Service Directory' },
  { emoji: '👥', label: 'Society Committee' },
  { emoji: '🚨', label: 'Emergency Directory' },
  { emoji: '💂', label: 'Guards Directory' },
];

export default function DirectoryScreen() {
  return (
    <View style={styles.flex}>
      <ScreenHeader title="Society Directory" right={<Text style={styles.history}>↺ Call History</Text>} />
      <Card padded={false} style={styles.list}>
        {SECTIONS.map((s) => (
          <ListRow key={s.label} title={s.label} leadingEmoji={s.emoji} onPress={() => {}} />
        ))}
      </Card>
    </View>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1, backgroundColor: colors.mist },
  history: { fontFamily: fonts.bodySemibold, fontSize: 13, color: colors.navyInk },
  list: { margin: spacing.lg, overflow: 'hidden' },
});
