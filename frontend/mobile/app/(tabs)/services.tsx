import { SafeAreaView } from 'react-native-safe-area-context';
import { ScrollView, StyleSheet, Text, View } from 'react-native';
import { Card, IconTile } from '@/components';
import { colors, fonts, spacing } from '@/theme/tokens';

const SERVICES = [
  { emoji: '🧹', label: 'Cleaning' },
  { emoji: '🔧', label: 'Plumbing' },
  { emoji: '🔌', label: 'Electrician' },
  { emoji: '🎨', label: 'Painting' },
  { emoji: '🐜', label: 'Pest Control' },
  { emoji: '💆', label: 'Salon at Home' },
  { emoji: '🚗', label: 'Car Wash' },
  { emoji: '🧺', label: 'Laundry' },
];

export default function ServicesScreen() {
  return (
    <SafeAreaView style={styles.safe} edges={['top']}>
      <View style={styles.header}>
        <Text style={styles.title}>Services</Text>
        <Text style={styles.subtitle}>Trusted home services, booked in a tap</Text>
      </View>
      <ScrollView contentContainerStyle={styles.content} showsVerticalScrollIndicator={false}>
        <Card>
          <View style={styles.grid}>
            {SERVICES.map((s) => (
              <IconTile key={s.label} emoji={s.emoji} label={s.label} tileColor={colors.mist} />
            ))}
          </View>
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
  content: { padding: spacing.lg },
  grid: { flexDirection: 'row', flexWrap: 'wrap', gap: spacing.sm, rowGap: spacing.lg, justifyContent: 'space-between' },
});
