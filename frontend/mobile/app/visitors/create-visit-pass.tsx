import { useState } from 'react';
import { Pressable, StyleSheet, Text, View } from 'react-native';
import { useRouter } from 'expo-router';
import { SafeAreaView } from 'react-native-safe-area-context';
import { ScreenHeader, Button } from '@/components';
import { colors, fonts, radius, spacing } from '@/theme/tokens';
import { useResident, useSociety } from '@/hooks/useData';

type DateChoice = 'today' | 'tomorrow' | 'pick';

export default function CreateVisitPassScreen() {
  const router = useRouter();
  const { data: resident } = useResident();
  const { data: society } = useSociety();
  const [when, setWhen] = useState<DateChoice>('today');
  const flat = resident?.flats[0];

  return (
    <SafeAreaView style={styles.safe} edges={['bottom']}>
      <ScreenHeader title="Create Visit Pass" />
      <View style={styles.content}>
        <Text style={styles.label}>Select Society</Text>
        <View style={styles.select}>
          <Text style={styles.selectText} numberOfLines={1}>
            {society?.name} · {flat?.code}
          </Text>
          <Text style={styles.caret}>⌄</Text>
        </View>

        <Text style={[styles.label, { marginTop: spacing.xl }]}>Select Visit Date</Text>
        <View style={styles.dateRow}>
          {(['today', 'tomorrow', 'pick'] as DateChoice[]).map((d) => {
            const on = d === when;
            const text = d === 'today' ? 'Today' : d === 'tomorrow' ? 'Tomorrow' : 'Pick a Date';
            return (
              <Pressable key={d} onPress={() => setWhen(d)} style={[styles.dateChip, on && styles.dateChipOn]}>
                <Text style={[styles.dateText, on && styles.dateTextOn]}>{text}</Text>
              </Pressable>
            );
          })}
        </View>
      </View>

      <View style={styles.footer}>
        <Button label="Request Now" onPress={() => router.push('/visitors/preapprove')} />
      </View>
    </SafeAreaView>
  );
}

const styles = StyleSheet.create({
  safe: { flex: 1, backgroundColor: colors.paper },
  content: { padding: spacing.lg, flex: 1 },
  label: { fontFamily: fonts.bodyBold, fontSize: 15, color: colors.navyInk, marginBottom: spacing.sm },
  select: {
    flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between',
    borderWidth: 1, borderColor: colors.line, borderRadius: radius.md, paddingHorizontal: spacing.lg, height: 56, backgroundColor: colors.mist,
  },
  selectText: { flex: 1, fontFamily: fonts.body, fontSize: 15, color: colors.muted },
  caret: { fontSize: 18, color: colors.muted },
  dateRow: { flexDirection: 'row', gap: spacing.md },
  dateChip: { flex: 1, height: 56, borderRadius: radius.md, borderWidth: 1, borderColor: colors.line, alignItems: 'center', justifyContent: 'center' },
  dateChipOn: { borderColor: colors.emerald, backgroundColor: colors.emeraldSoft },
  dateText: { fontFamily: fonts.bodySemibold, fontSize: 15, color: colors.muted },
  dateTextOn: { color: colors.emeraldDeep },
  footer: { padding: spacing.lg },
});
