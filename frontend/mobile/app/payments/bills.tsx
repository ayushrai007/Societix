import { ScrollView, StyleSheet, Text, View } from 'react-native';
import { ScreenHeader, Card, Pill, Button } from '@/components';
import { colors, fonts, spacing } from '@/theme/tokens';
import { formatPaise } from '@/lib/money';
import { formatDate } from '@/lib/date';
import { useBills } from '@/hooks/useData';
import type { BillKind } from '@/data/types';

const EMOJI: Record<BillKind, string> = {
  maintenance: '🧾',
  utility: '💡',
  rent: '🏠',
};

export default function BillsScreen() {
  const { data } = useBills();
  return (
    <View style={styles.flex}>
      <ScreenHeader title="My Bills" />
      <ScrollView contentContainerStyle={styles.content}>
        {(data ?? []).map((b) => {
          const paid = b.status === 'paid';
          return (
            <Card key={b.id} style={styles.card}>
              <Text style={styles.emoji}>{EMOJI[b.kind]}</Text>
              <View style={{ flex: 1 }}>
                <Text style={styles.title}>{b.title}</Text>
                <Text style={styles.due}>Due {formatDate(b.dueDate)}</Text>
              </View>
              <View style={styles.right}>
                <Text style={styles.amount}>{formatPaise(b.amountMinor)}</Text>
                {paid ? (
                  <Pill label="Paid" tone="emerald" />
                ) : (
                  <Button label="Pay" variant="primary" fullWidth={false} style={styles.payBtn} />
                )}
              </View>
            </Card>
          );
        })}
      </ScrollView>
    </View>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1, backgroundColor: colors.mist },
  content: { padding: spacing.lg, gap: spacing.md },
  card: { flexDirection: 'row', alignItems: 'center', gap: spacing.md },
  emoji: { fontSize: 30 },
  title: { fontFamily: fonts.bodySemibold, fontSize: 15.5, color: colors.navyInk },
  due: { fontFamily: fonts.body, fontSize: 13, color: colors.muted, marginTop: 2 },
  right: { alignItems: 'flex-end', gap: 6 },
  amount: { fontFamily: fonts.bodyBold, fontSize: 16, color: colors.navyInk },
  payBtn: { height: 38, paddingHorizontal: 22 },
});
