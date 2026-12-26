import { Pressable, StyleSheet, Text, View } from 'react-native';
import { useLocalSearchParams, useRouter } from 'expo-router';
import { SafeAreaView } from 'react-native-safe-area-context';
import * as Clipboard from 'expo-clipboard';
import { Button, QRTicket } from '@/components';
import { colors, fonts, radius, spacing } from '@/theme/tokens';
import { formatLongDate } from '@/lib/date';
import { useResident, useSociety } from '@/hooks/useData';

export default function InvitePassScreen() {
  const router = useRouter();
  const params = useLocalSearchParams<{ code?: string; token?: string; guest?: string }>();
  const { data: resident } = useResident();
  const { data: society } = useSociety();

  const code = params.code ?? '000000';
  const token = params.token ?? 'societix:invite:000000';
  const flat = resident?.flats[0];

  const share = async () => {
    await Clipboard.setStringAsync(
      `You're invited! Flat ${flat?.code} · ${society?.name}. Gate code: ${code}`,
    );
  };

  return (
    <SafeAreaView style={styles.safe} edges={['top', 'bottom']}>
      <Pressable style={styles.close} onPress={() => router.dismissAll?.() ?? router.back()} hitSlop={12}>
        <Text style={styles.closeText}>✕</Text>
      </Pressable>

      <View style={styles.card}>
        <Text style={styles.hello}>Hello</Text>
        <Text style={styles.heading}>{resident?.name ?? 'You'} has invited you!</Text>
        <Text style={styles.date}>{formatLongDate(new Date().toISOString())}</Text>
        <View style={styles.divider} />
        <Text style={styles.address}>
          {flat?.code}, {flat?.block} — {society?.name}
        </Text>
        <Text style={styles.city}>{society?.city}</Text>

        <View style={styles.ticketWrap}>
          <QRTicket value={token} code={code} />
        </View>

        <Button label="Share Invite" variant="primary" onPress={share} style={styles.share} />
      </View>
    </SafeAreaView>
  );
}

const styles = StyleSheet.create({
  safe: { flex: 1, backgroundColor: colors.emeraldSoft },
  close: { alignSelf: 'flex-end', padding: spacing.lg },
  closeText: { fontSize: 24, color: colors.navyInk },
  card: { flex: 1, backgroundColor: '#f3f7ef', borderRadius: radius.xl, margin: spacing.md, padding: spacing.xl, alignItems: 'center' },
  hello: { fontFamily: fonts.display, fontSize: 24, color: colors.muted, marginTop: spacing.lg },
  heading: { fontFamily: fonts.display, fontSize: 30, lineHeight: 34, color: colors.navyInk, textAlign: 'center', marginTop: spacing.sm },
  date: { fontFamily: fonts.bodySemibold, fontSize: 16, color: colors.navyInk, marginTop: spacing.lg },
  divider: { height: 1, width: '70%', backgroundColor: colors.lineStrong, marginVertical: spacing.lg },
  address: { fontFamily: fonts.bodySemibold, fontSize: 15, color: colors.navyInk, textAlign: 'center' },
  city: { fontFamily: fonts.body, fontSize: 14, color: colors.muted, marginTop: 4 },
  ticketWrap: { marginTop: spacing.xl },
  share: { marginTop: 'auto', alignSelf: 'stretch' },
});
