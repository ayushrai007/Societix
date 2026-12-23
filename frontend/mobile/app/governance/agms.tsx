import { ScrollView, StyleSheet, Text, View } from 'react-native';
import { ScreenHeader, Card, Pill, Button } from '@/components';
import { colors, fonts, radius, spacing } from '@/theme/tokens';
import { formatDate } from '@/lib/date';
import { useAgms, useResolutions, useCastVote } from '@/hooks/useData';
import type { VoteChoice } from '@/data/types';

export default function GovernanceScreen() {
  const { data: agms } = useAgms();
  const agm = agms?.[0];
  const { data: resolutions } = useResolutions(agm?.id ?? '');
  const castVote = useCastVote(agm?.id ?? '');

  return (
    <View style={styles.flex}>
      <ScreenHeader title="AGM & e-Voting" />
      <ScrollView contentContainerStyle={styles.content}>
        {agm ? (
          <Card style={styles.agmCard}>
            <View style={styles.agmHead}>
              <Text style={styles.agmTitle}>{agm.title}</Text>
              <Pill label={`${agm.quorumPercent}% quorum`} tone="gold" />
            </View>
            <Text style={styles.agmMeta}>Scheduled · {formatDate(agm.scheduledAt)}</Text>
            <View style={styles.quorumBar}>
              <View style={[styles.quorumFill, { width: `${agm.quorumPercent}%` }]} />
            </View>
            <Text style={styles.agmNote}>
              {agm.resolutionCount} resolutions open for secret, verifiable e-voting.
            </Text>
          </Card>
        ) : null}

        <Text style={styles.sectionLabel}>RESOLUTIONS</Text>
        {(resolutions ?? []).map((r) => {
          const voted = !!r.myVote;
          return (
            <Card key={r.id} style={styles.resCard}>
              <Text style={styles.resTitle}>{r.title}</Text>
              <Text style={styles.resDesc}>{r.description}</Text>
              {voted ? (
                <View style={styles.votedRow}>
                  <Pill label={`You voted: ${r.myVote}`} tone="emerald" />
                  {r.tally ? (
                    <Text style={styles.tally}>
                      For {r.tally.for} · Against {r.tally.against} · Abstain {r.tally.abstain}
                    </Text>
                  ) : null}
                </View>
              ) : (
                <View style={styles.voteRow}>
                  {(['for', 'against', 'abstain'] as VoteChoice[]).map((c) => (
                    <Button
                      key={c}
                      label={c[0].toUpperCase() + c.slice(1)}
                      variant={c === 'for' ? 'primary' : c === 'against' ? 'coral' : 'ghost'}
                      fullWidth={false}
                      style={styles.voteBtn}
                      loading={castVote.isPending}
                      onPress={() => castVote.mutate({ resolutionId: r.id, choice: c })}
                    />
                  ))}
                </View>
              )}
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
  agmCard: { gap: spacing.sm },
  agmHead: { flexDirection: 'row', justifyContent: 'space-between', alignItems: 'center', gap: spacing.md },
  agmTitle: { flex: 1, fontFamily: fonts.bodyBold, fontSize: 17, color: colors.navyInk },
  agmMeta: { fontFamily: fonts.body, fontSize: 13, color: colors.muted },
  quorumBar: { height: 8, borderRadius: 4, backgroundColor: colors.mist2, overflow: 'hidden', marginTop: 4 },
  quorumFill: { height: 8, borderRadius: 4, backgroundColor: colors.emerald },
  agmNote: { fontFamily: fonts.body, fontSize: 13.5, color: colors.muted, marginTop: 4 },

  sectionLabel: { fontFamily: fonts.bodyBold, fontSize: 12.5, letterSpacing: 0.8, color: colors.muted2, marginTop: spacing.md },
  resCard: { gap: spacing.sm },
  resTitle: { fontFamily: fonts.bodySemibold, fontSize: 15.5, color: colors.navyInk },
  resDesc: { fontFamily: fonts.body, fontSize: 14, lineHeight: 20, color: colors.muted },
  voteRow: { flexDirection: 'row', gap: spacing.sm, marginTop: spacing.sm },
  voteBtn: { flex: 1, height: 44, paddingHorizontal: 0 },
  votedRow: { gap: 6, marginTop: spacing.sm },
  tally: { fontFamily: fonts.body, fontSize: 13, color: colors.muted },
});
