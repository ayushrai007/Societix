import { ScrollView, StyleSheet, Switch, Text, View } from 'react-native';
import { ScreenHeader, Card } from '@/components';
import { colors, fonts, radius, spacing } from '@/theme/tokens';
import { formatDate } from '@/lib/date';
import { useConsents, usePurgeStatus, useSetConsent } from '@/hooks/useData';

export default function DataControlsScreen() {
  const { data: consents } = useConsents();
  const { data: purge } = usePurgeStatus();
  const setConsent = useSetConsent();

  return (
    <View style={styles.flex}>
      <ScreenHeader title="Privacy & Data" />
      <ScrollView contentContainerStyle={styles.content}>
        {/* Brand promise banner */}
        <Card style={styles.promise}>
          <Text style={styles.promiseEmoji}>🛡️</Text>
          <View style={{ flex: 1 }}>
            <Text style={styles.promiseTitle}>No ads. No trackers. Ever.</Text>
            <Text style={styles.promiseSub}>
              Societix never sells your data. Visitor records auto-delete after{' '}
              {purge?.visitorDataRetentionDays ?? 30} days.
            </Text>
          </View>
        </Card>

        {purge ? (
          <Card style={styles.purgeCard}>
            <Text style={styles.sectionTitle}>Visitor data purge</Text>
            <Row label="Retention period" value={`${purge.visitorDataRetentionDays} days`} />
            <Row label="Next auto-purge" value={formatDate(purge.nextPurgeAt)} />
            <Row label="Records pending purge" value={String(purge.recordsPendingPurge)} />
          </Card>
        ) : null}

        <Text style={styles.sectionLabel}>WHO CAN SEE YOUR DETAILS</Text>
        <Card padded={false} style={styles.consentCard}>
          {(consents ?? []).map((c, i) => (
            <View key={c.id} style={[styles.consentRow, i > 0 && styles.consentDivider]}>
              <View style={{ flex: 1 }}>
                <Text style={styles.consentLabel}>{c.label}</Text>
                <Text style={styles.consentDesc}>{c.description}</Text>
              </View>
              <Switch
                value={c.granted}
                disabled={c.required}
                onValueChange={(granted) => setConsent.mutate({ id: c.id, granted })}
                trackColor={{ true: colors.emerald, false: colors.lineStrong }}
              />
            </View>
          ))}
        </Card>
        <Text style={styles.footnote}>
          Required items keep your account, billing and gate access working and can’t be turned off.
        </Text>
      </ScrollView>
    </View>
  );
}

function Row({ label, value }: { label: string; value: string }) {
  return (
    <View style={styles.row}>
      <Text style={styles.rowLabel}>{label}</Text>
      <Text style={styles.rowValue}>{value}</Text>
    </View>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1, backgroundColor: colors.mist },
  content: { padding: spacing.lg, gap: spacing.lg },
  promise: { flexDirection: 'row', gap: spacing.md, backgroundColor: colors.emeraldSoft, borderColor: colors.emeraldSoft },
  promiseEmoji: { fontSize: 30 },
  promiseTitle: { fontFamily: fonts.bodyBold, fontSize: 16, color: colors.emeraldDeep },
  promiseSub: { fontFamily: fonts.body, fontSize: 13.5, lineHeight: 19, color: colors.navyInk, marginTop: 4 },

  purgeCard: { gap: spacing.sm },
  sectionTitle: { fontFamily: fonts.bodyBold, fontSize: 15, color: colors.navyInk, marginBottom: 4 },
  row: { flexDirection: 'row', justifyContent: 'space-between', paddingVertical: 6 },
  rowLabel: { fontFamily: fonts.body, fontSize: 14, color: colors.muted },
  rowValue: { fontFamily: fonts.bodySemibold, fontSize: 14, color: colors.navyInk },

  sectionLabel: { fontFamily: fonts.bodyBold, fontSize: 12.5, letterSpacing: 0.8, color: colors.muted2 },
  consentCard: { overflow: 'hidden' },
  consentRow: { flexDirection: 'row', alignItems: 'center', gap: spacing.md, padding: spacing.lg },
  consentDivider: { borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: colors.line },
  consentLabel: { fontFamily: fonts.bodySemibold, fontSize: 14.5, color: colors.navyInk },
  consentDesc: { fontFamily: fonts.body, fontSize: 13, color: colors.muted, marginTop: 2 },
  footnote: { fontFamily: fonts.body, fontSize: 12.5, color: colors.muted2, lineHeight: 18 },
});
