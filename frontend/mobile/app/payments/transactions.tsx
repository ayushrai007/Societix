import { ScrollView, StyleSheet, Text, View } from 'react-native';
import { ScreenHeader } from '@/components';
import { colors, fonts, spacing } from '@/theme/tokens';
import { formatPaise } from '@/lib/money';
import { formatDate } from '@/lib/date';
import { useTransactions } from '@/hooks/useData';
import type { PaymentStatus } from '@/data/types';

const STATUS_COLOR: Record<PaymentStatus, string> = {
  paid: colors.emerald,
  failed: colors.coral,
  pending: colors.warning,
};

export default function TransactionsScreen() {
  const { data } = useTransactions();
  return (
    <View style={styles.flex}>
      <ScreenHeader title="Transactions History" />
      <ScrollView contentContainerStyle={styles.content}>
        <View style={styles.topRow}>
          <Text style={styles.sectionLabel}>PAYMENTS</Text>
          <Text style={styles.filter}>FILTER BY ⌄</Text>
        </View>
        {(data ?? []).map((t) => (
          <View key={t.id} style={styles.card}>
            <View style={styles.cardHead}>
              <Text style={styles.txnId}>Transaction: {t.refNumber}</Text>
            </View>
            <View style={styles.cardBody}>
              <Text style={styles.amount}>{formatPaise(t.amountMinor)}</Text>
              <View style={styles.bodyRow}>
                <Text style={[styles.status, { color: STATUS_COLOR[t.status] }]}>
                  {t.status[0].toUpperCase() + t.status.slice(1)}
                </Text>
                <Text style={styles.date}>{formatDate(t.paidAt)}</Text>
                {t.receiptUrl ? <Text style={styles.receipt}>VIEW RECEIPT</Text> : null}
              </View>
            </View>
          </View>
        ))}
      </ScrollView>
    </View>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1, backgroundColor: colors.mist },
  content: { padding: spacing.lg, gap: spacing.lg },
  topRow: { flexDirection: 'row', justifyContent: 'space-between' },
  sectionLabel: { fontFamily: fonts.bodySemibold, fontSize: 13, letterSpacing: 0.6, color: colors.muted2 },
  filter: { fontFamily: fonts.bodySemibold, fontSize: 13, color: colors.muted },
  card: { backgroundColor: colors.paper, borderRadius: 14, overflow: 'hidden', borderWidth: StyleSheet.hairlineWidth, borderColor: colors.line },
  cardHead: { backgroundColor: colors.mist2, paddingHorizontal: spacing.lg, paddingVertical: spacing.md },
  txnId: { fontFamily: fonts.bodyMedium, fontSize: 14, color: colors.muted },
  cardBody: { padding: spacing.lg },
  amount: { fontFamily: fonts.bodyBold, fontSize: 20, color: colors.navyInk },
  bodyRow: { flexDirection: 'row', alignItems: 'center', marginTop: spacing.sm, gap: spacing.md },
  status: { fontFamily: fonts.bodySemibold, fontSize: 14 },
  date: { fontFamily: fonts.body, fontSize: 13, color: colors.muted2 },
  receipt: { marginLeft: 'auto', fontFamily: fonts.bodyBold, fontSize: 13, color: colors.emeraldDeep },
});
