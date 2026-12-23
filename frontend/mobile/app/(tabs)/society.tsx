import { ScrollView, StyleSheet, Text, View } from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';
import { useRouter } from 'expo-router';
import {
  Card,
  IconTile,
  Pill,
  SectionLabel,
  Avatar,
} from '@/components';
import { colors, fonts, radius, spacing } from '@/theme/tokens';
import { useResident, useSociety, useSocietyContacts, useTodos } from '@/hooks/useData';

const ACTIONS = [
  { emoji: '🎧', label: 'Helpdesk' },
  { emoji: '🚪', label: 'Gate Pass', route: '/visitors/gate-passes' },
  { emoji: '📱', label: 'Pinless Entry' },
  { emoji: '📇', label: 'Directory', route: '/society/directory' },
  { emoji: '🏊', label: 'Amenities', route: '/society/amenities' },
  { emoji: '🛒', label: 'Market Place', route: '/(tabs)/market' },
  { emoji: '📣', label: 'Notices', route: '/society/notices' },
  { emoji: '💬', label: 'Forum', route: '/society/forum' },
  { emoji: '🗳️', label: 'AGM & Votes', route: '/governance/agms' },
  { emoji: '🔒', label: 'Privacy', route: '/privacy/data-controls' },
];

export default function SocietyScreen() {
  const router = useRouter();
  const { data: resident } = useResident();
  const { data: society } = useSociety();
  const { data: contacts } = useSocietyContacts();
  const { data: todos } = useTodos();

  const go = (route?: string) => route && router.push(route as never);
  const completion = resident?.profileCompletion ?? 12;

  return (
    <SafeAreaView style={styles.safe} edges={['top']}>
      <ScrollView contentContainerStyle={styles.content} showsVerticalScrollIndicator={false}>
        {/* Society banner */}
        <View style={styles.banner}>
          <Text style={styles.bannerPin}>📍</Text>
          <Text style={styles.bannerName} numberOfLines={2}>
            {society?.name ?? 'Your Society'}
          </Text>
        </View>

        {/* Action cards row */}
        <View style={styles.actionCards}>
          <View style={styles.actionColLeft}>
            <ActionCard emoji="📝" title="Create A Post" subtitle="Ask your Society" onPress={() => go('/society/forum')} />
            <ActionCard emoji="➕" title="Pre-Approve" subtitle="Invite people" onPress={() => go('/visitors/preapprove')} />
          </View>
          <ProfileCard completion={completion} onPress={() => router.push('/profile')} />
          <View style={styles.actionColRight}>
            <MiniCard emoji="🆘" title="SOS" tone="coral" />
            <MiniCard emoji="📞" title="Call Guard" tone="emerald" />
          </View>
        </View>

        {/* Your To-do's */}
        <SectionLabel title={`Your To-do's  ·  ${todos?.length ?? 0}`} />
        {(todos ?? []).map((t) => (
          <Card key={t.id} style={styles.todoCard} padded={false}>
            <View style={styles.todoInner}>
              <Avatar size={34} glyph="🖼️" tint={colors.mist2} />
              <View style={{ flex: 1 }}>
                <Text style={styles.todoTitle}>{t.title}</Text>
                <Text style={styles.todoSub}>{t.subtitle}</Text>
              </View>
              <Pill label="Pending" tone="coral" />
              <Text style={styles.todoCta}>{t.action} ›</Text>
            </View>
          </Card>
        ))}

        {/* Forum teaser */}
        <Card style={styles.teaser} onTouchEnd={() => go('/society/forum')}>
          <Text style={styles.teaserEmoji}>💬</Text>
          <View style={{ flex: 1 }}>
            <Text style={styles.teaserTitle}>Forum posts in your society</Text>
            <Text style={styles.teaserSub}>Connect with your fellow residents</Text>
          </View>
          <Text style={styles.chevron}>›</Text>
        </Card>

        {/* Society Actions grid */}
        <SectionLabel title="Society Actions" />
        <Card>
          <View style={styles.grid}>
            {ACTIONS.map((a) => (
              <IconTile key={a.label} emoji={a.emoji} label={a.label} tileColor={colors.mist} onPress={() => go(a.route)} />
            ))}
          </View>
        </Card>

        {/* Society contacts */}
        <SectionLabel title="Society contacts" action={<Text style={styles.seeAll}>See All</Text>} />
        <View style={styles.chips}>
          {['Emergency directory', 'Security', 'Housekeeping'].map((c, i) => (
            <View key={c} style={[styles.chip, i === 0 && styles.chipOn]}>
              <Text style={[styles.chipText, i === 0 && styles.chipTextOn]}>{c}</Text>
            </View>
          ))}
        </View>
        {(contacts ?? []).slice(0, 2).map((c) => (
          <Card key={c.id} style={styles.contactCard}>
            <Avatar size={44} glyph="🧑‍💼" />
            <View style={{ flex: 1 }}>
              <Text style={styles.contactName}>{c.name}</Text>
              <Text style={styles.contactRole}>{c.role}</Text>
            </View>
            <Text style={styles.callEmoji}>📞</Text>
          </Card>
        ))}
      </ScrollView>
    </SafeAreaView>
  );
}

function ActionCard({ emoji, title, subtitle, onPress }: { emoji: string; title: string; subtitle: string; onPress?: () => void }) {
  return (
    <Card style={styles.actionCard} onTouchEnd={onPress}>
      <Text style={styles.actionEmoji}>{emoji}</Text>
      <View style={{ flex: 1 }}>
        <Text style={styles.actionTitle}>{title}</Text>
        <Text style={styles.actionSub}>{subtitle}</Text>
      </View>
    </Card>
  );
}

function MiniCard({ emoji, title, tone }: { emoji: string; title: string; tone: 'coral' | 'emerald' }) {
  return (
    <Card style={styles.miniCard}>
      <View style={[styles.miniBadge, { backgroundColor: tone === 'coral' ? colors.coral : colors.emerald }]}>
        <Text style={styles.miniBadgeText}>{emoji}</Text>
      </View>
      <Text style={styles.miniTitle}>{title}</Text>
    </Card>
  );
}

function ProfileCard({ completion, onPress }: { completion: number; onPress?: () => void }) {
  return (
    <Card style={styles.profileCard} onTouchEnd={onPress}>
      <View style={styles.profileRing}>
        <Avatar size={46} glyph="👤" tint={colors.mist2} />
        <View style={styles.profileBadge}>
          <Text style={styles.profileBadgeText}>{completion}%</Text>
        </View>
      </View>
      <Text style={styles.actionTitle}>Profile</Text>
      <Text style={styles.actionSub}>Add Details</Text>
    </Card>
  );
}

const styles = StyleSheet.create({
  safe: { flex: 1, backgroundColor: colors.mist },
  content: { padding: spacing.lg, paddingBottom: 90 },

  banner: {
    height: 150,
    borderRadius: radius.xl,
    backgroundColor: colors.navy,
    padding: spacing.lg,
    justifyContent: 'flex-end',
  },
  bannerPin: { fontSize: 22 },
  bannerName: { fontFamily: fonts.display, fontSize: 22, color: '#fff', marginTop: 4 },

  actionCards: { flexDirection: 'row', gap: spacing.sm, marginTop: spacing.md },
  actionColLeft: { flex: 1.3, gap: spacing.sm },
  actionColRight: { flex: 0.9, gap: spacing.sm },

  actionCard: { flexDirection: 'row', alignItems: 'center', gap: 8, paddingVertical: spacing.md },
  actionEmoji: { fontSize: 24 },
  actionTitle: { fontFamily: fonts.bodySemibold, fontSize: 14, color: colors.navyInk },
  actionSub: { fontFamily: fonts.body, fontSize: 12, color: colors.muted, marginTop: 1 },

  profileCard: { flex: 1, alignItems: 'center', justifyContent: 'center', paddingVertical: spacing.md },
  profileRing: { marginBottom: 6 },
  profileBadge: {
    position: 'absolute', bottom: -4, alignSelf: 'center',
    backgroundColor: colors.coral, borderRadius: radius.pill, paddingHorizontal: 7, paddingVertical: 2,
  },
  profileBadgeText: { color: '#fff', fontFamily: fonts.bodyBold, fontSize: 10 },

  miniCard: { flexDirection: 'row', alignItems: 'center', gap: 8, paddingVertical: spacing.md },
  miniBadge: { width: 30, height: 30, borderRadius: 15, alignItems: 'center', justifyContent: 'center' },
  miniBadgeText: { fontSize: 15 },
  miniTitle: { fontFamily: fonts.bodySemibold, fontSize: 13.5, color: colors.navyInk },

  todoCard: { marginBottom: spacing.sm },
  todoInner: { flexDirection: 'row', alignItems: 'center', padding: spacing.md, gap: spacing.sm },
  todoTitle: { fontFamily: fonts.bodySemibold, fontSize: 14, color: colors.navyInk },
  todoSub: { fontFamily: fonts.body, fontSize: 12.5, color: colors.muted },
  todoCta: { fontFamily: fonts.bodySemibold, fontSize: 12.5, color: colors.emeraldDeep },

  teaser: { flexDirection: 'row', alignItems: 'center', gap: spacing.md, marginTop: spacing.lg },
  teaserEmoji: { fontSize: 30 },
  teaserTitle: { fontFamily: fonts.bodySemibold, fontSize: 15, color: colors.navyInk },
  teaserSub: { fontFamily: fonts.body, fontSize: 13, color: colors.muted, marginTop: 2 },
  chevron: { fontSize: 26, color: colors.muted2 },

  grid: { flexDirection: 'row', flexWrap: 'wrap', gap: spacing.sm, rowGap: spacing.lg, justifyContent: 'space-between' },

  seeAll: { fontFamily: fonts.bodySemibold, fontSize: 13, color: colors.muted },
  chips: { flexDirection: 'row', gap: 8, marginBottom: spacing.md },
  chip: { paddingHorizontal: 14, paddingVertical: 8, borderRadius: radius.pill, borderWidth: 1, borderColor: colors.line, backgroundColor: colors.paper },
  chipOn: { borderColor: colors.emerald, backgroundColor: colors.emeraldSoft },
  chipText: { fontFamily: fonts.bodyMedium, fontSize: 13, color: colors.muted },
  chipTextOn: { color: colors.emeraldDeep },

  contactCard: { flexDirection: 'row', alignItems: 'center', gap: spacing.md, marginBottom: spacing.sm },
  contactName: { fontFamily: fonts.bodySemibold, fontSize: 15, color: colors.navyInk },
  contactRole: { fontFamily: fonts.body, fontSize: 13, color: colors.muted },
  callEmoji: { fontSize: 22 },
});
