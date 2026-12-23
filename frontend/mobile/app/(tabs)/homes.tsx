import { SafeAreaView } from 'react-native-safe-area-context';
import { ScrollView, StyleSheet, Text, View } from 'react-native';
import { useRouter } from 'expo-router';
import { Card, ListRow } from '@/components';
import { colors, fonts, radius, spacing } from '@/theme/tokens';
import { useResident } from '@/hooks/useData';

export default function HomesScreen() {
  const router = useRouter();
  const { data: resident } = useResident();
  const flat = resident?.flats[0];

  return (
    <SafeAreaView style={styles.safe} edges={['top']}>
      <View style={styles.header}>
        <Text style={styles.title}>Homes</Text>
        <Text style={styles.subtitle}>Your flats and address book</Text>
      </View>
      <ScrollView contentContainerStyle={styles.content} showsVerticalScrollIndicator={false}>
        {flat ? (
          <Card style={styles.flatCard}>
            <Text style={styles.flatCode}>{flat.code}</Text>
            <Text style={styles.flatSociety} numberOfLines={2}>
              {flat.societyName}
            </Text>
            <View style={styles.passRow}>
              <Text style={styles.passLabel}>PASSCODE</Text>
              <Text style={styles.passValue}>{flat.passcode}</Text>
            </View>
          </Card>
        ) : null}
        <Card padded={false} style={styles.list}>
          <ListRow title="Profile & family" leadingEmoji="👨‍👩‍👧" onPress={() => router.push('/profile')} />
          <ListRow title="Documents" leadingEmoji="📄" onPress={() => router.push('/profile')} />
          <ListRow title="Add / manage flat" leadingEmoji="➕" onPress={() => router.push('/profile')} />
        </Card>
      </ScrollView>
    </SafeAreaView>
  );
}

const styles = StyleSheet.create({
  safe: { flex: 1, backgroundColor: colors.mist },
  header: { paddingHorizontal: spacing.lg, paddingTop: spacing.md, paddingBottom: spacing.sm },
  title: { fontFamily: fonts.display, fontSize: 28, color: colors.navy },
  subtitle: { fontFamily: fonts.body, fontSize: 14, color: colors.muted, marginTop: 4 },
  content: { padding: spacing.lg, gap: spacing.lg },
  flatCard: { gap: 4 },
  flatCode: { fontFamily: fonts.bodyBold, fontSize: 20, color: colors.navyInk },
  flatSociety: { fontFamily: fonts.body, fontSize: 14, color: colors.muted },
  passRow: {
    marginTop: spacing.md, alignSelf: 'flex-start', alignItems: 'center',
    backgroundColor: colors.emeraldSoft, borderRadius: radius.md, paddingHorizontal: 16, paddingVertical: 8,
  },
  passLabel: { fontFamily: fonts.bodySemibold, fontSize: 10, letterSpacing: 1, color: colors.emeraldDeep },
  passValue: { fontFamily: fonts.bodyBold, fontSize: 20, color: colors.navyInk },
  list: { overflow: 'hidden' },
});
