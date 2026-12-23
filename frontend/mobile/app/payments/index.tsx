import { useState } from 'react';
import { ScrollView, StyleSheet, Text, View } from 'react-native';
import { useRouter } from 'expo-router';
import { ScreenHeader, SegmentedTabs, EmptyState, Card } from '@/components';
import { colors, fonts, radius, spacing } from '@/theme/tokens';
import { formatPaise } from '@/lib/money';
import { formatDate } from '@/lib/date';
import { useDues, useLedger } from '@/hooks/useData';

const TABS = [
  { key: 'dues', label: 'Dues' },
  { key: 'ledger', label: 'Ledger' },
  { key: 'advance', label: 'Advance' },
];

export default function PaymentsScreen() {
  const router = useRouter();
  const [tab, setTab] = useState('dues');

  return (
    <View style={styles.flex}>
      <ScreenHeader
        title="Payments"
        right={
          <Text style={styles.history} onPress={() => router.push('/payments/transactions')}>
            ↺ History
          </Text>
        }
      />
      <SegmentedTabs tabs={TABS} active={tab} onChange={setTab} />
      {tab === 'dues' && <DuesTab />}
      {tab === 'ledger' && <LedgerTab />}
      {tab === 'advance' && (
        <EmptyState emoji="💰" title="No advance balance" message="Pay ahead and your advance balance will show here." />
      )}
    </View>
  );
}

function DuesTab() {
  const { data } = useDues();
  const total = data?.totalDueMinor ?? 0;
  return (
    <ScrollView contentContainerStyle={styles.content}>
      <Card style={styles.totalCard}>
        <Text style={styles.totalEmoji}>⏱️</Text>
        <Text style={styles.totalLabel}>Total Dues</Text>
        <Text style={styles.totalValue}>{formatPaise(total)}</Text>
      </Card>
      {total === 0 ? (
        <EmptyState
          emoji="🧾"
          title="All Clear! No Dues"
          message="Now pay when your next bill gets generated"
        />
      ) : null}
    </ScrollView>
  );
}

function LedgerTab() {
  const { data } = useLedger();
  if (!data) return null;
  return (
    <ScrollView contentContainerStyle={styles.content}>
      <View style={styles.periodRow}>
        <Text style={styles.period}>{data.periodLabel}</Text>
        <Text style={styles.caret}>⌄</Text>
      </View>
      <View style={styles.balanceRow}>
        <Text style={styles.balanceLabel}>Opening Balance:</Text>
        <Text style={styles.balanceValue}>{formatPaise(data.openingBalanceMinor, { withDecimals: false })}</Text>
      </View>
      {data.entries.map((e) => (
        <View key={e.id} style={styles.entry}>
          <View style={{ flex: 1 }}>
            <Text style={styles.entryDate}>{formatDate(e.date)}</Text>
            <Text style={styles.entryDesc}>{e.description}</Text>
            <Text style={styles.entryRef}>Ref Number : {e.refNumber}</Text>
          </View>
          <View style={styles.entryAmountCol}>
            <Text style={styles.entryAmount}>{formatPaise(e.amountMinor)}</Text>
            <Text style={[styles.arrow, { color: e.direction === 'debit' ? colors.emerald : colors.coral }]}>
              {e.direction === 'debit' ? '↙' : '↗'}
            </Text>
          </View>
        </View>
      ))}
      <View style={styles.balanceRow}>
        <Text style={styles.balanceLabel}>Closing Balance:</Text>
        <Text style={styles.balanceValue}>{formatPaise(data.closingBalanceMinor, { withDecimals: false })}</Text>
      </View>
    </ScrollView>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1, backgroundColor: colors.mist },
  content: { padding: spacing.lg, flexGrow: 1 },
  history: { fontFamily: fonts.bodySemibold, fontSize: 14, color: colors.navyInk },

  totalCard: { flexDirection: 'row', alignItems: 'center', gap: spacing.md },
  totalEmoji: { fontSize: 28 },
  totalLabel: { flex: 1, fontFamily: fonts.bodySemibold, fontSize: 16, color: colors.warning },
  totalValue: { fontFamily: fonts.bodyBold, fontSize: 24, color: colors.navyInk },

  periodRow: { flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', paddingBottom: spacing.md, borderBottomWidth: 2, borderBottomColor: colors.emerald, marginBottom: spacing.md },
  period: { fontFamily: fonts.bodyMedium, fontSize: 15, color: colors.navyInk },
  caret: { fontSize: 18, color: colors.muted },

  balanceRow: { flexDirection: 'row', justifyContent: 'space-between', backgroundColor: colors.mist2, borderRadius: radius.md, padding: spacing.lg, marginVertical: spacing.sm },
  balanceLabel: { fontFamily: fonts.bodyMedium, fontSize: 15, color: colors.navyInk },
  balanceValue: { fontFamily: fonts.bodyBold, fontSize: 16, color: colors.navyInk },

  entry: { flexDirection: 'row', paddingVertical: spacing.md, borderBottomWidth: StyleSheet.hairlineWidth, borderBottomColor: colors.line, gap: spacing.md },
  entryDate: { fontFamily: fonts.bodySemibold, fontSize: 14, color: colors.navyInk },
  entryDesc: { fontFamily: fonts.body, fontSize: 13, color: colors.muted, marginTop: 4 },
  entryRef: { fontFamily: fonts.body, fontSize: 13, color: colors.muted2, marginTop: 4 },
  entryAmountCol: { alignItems: 'flex-end', flexDirection: 'row', gap: 6 },
  entryAmount: { fontFamily: fonts.bodyBold, fontSize: 15, color: colors.navyInk },
  arrow: { fontSize: 16 },
});
