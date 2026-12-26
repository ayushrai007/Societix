import { useState } from 'react';
import { ScrollView, StyleSheet, Text, View } from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';
import { useRouter } from 'expo-router';
import {
  HomeHeader,
  BannerCarousel,
  Banner,
  Card,
  IconTile,
  Avatar,
  Fab,
  Pill,
  SectionLabel,
} from '@/components';
import { colors, fonts, radius, spacing } from '@/theme/tokens';
import { useResident, useFrequentVisitors } from '@/hooks/useData';

const BANNERS: Banner[] = [
  {
    id: 'b1',
    title: 'Pay dues in two taps',
    subtitle: 'UPI, cards, net-banking — straight to your society account.',
    chips: ['Dues', 'Receipts'],
    bg: colors.navy,
    emoji: '💳',
  },
  {
    id: 'b2',
    title: 'Your gate, your rules',
    subtitle: 'Pre-approve guests with a QR invite before they arrive.',
    chips: ['Visitors', 'QR Pass'],
    bg: colors.emeraldDeep,
    emoji: '🛡️',
  },
];

type QuickTab = 'visitors' | 'bills' | 'society' | 'services';

const QUICK: Record<QuickTab, { emoji: string; label: string; route?: string }[]> = {
  visitors: [
    { emoji: '➕', label: 'Pre-Approve', route: '/visitors/preapprove' },
    { emoji: '🎟️', label: 'Visit Pass', route: '/visitors/create-visit-pass' },
    { emoji: '🚪', label: 'Gate Passes', route: '/visitors/gate-passes' },
  ],
  bills: [
    { emoji: '🧾', label: 'Maintenance Bill', route: '/payments' },
    { emoji: '💡', label: 'Utility', route: '/payments/bills' },
    { emoji: '🏠', label: 'Pay Rent', route: '/payments/bills' },
  ],
  society: [
    { emoji: '🏊', label: 'Amenities', route: '/society/amenities' },
    { emoji: '💬', label: 'Society Forum', route: '/society/forum' },
    { emoji: '📇', label: 'Directory', route: '/society/directory' },
    { emoji: '📣', label: 'Notices', route: '/society/notices' },
  ],
  services: [
    { emoji: '🎧', label: 'Helpdesk' },
    { emoji: '🧹', label: 'Daily Helps' },
    { emoji: '🛒', label: 'Market Place', route: '/(tabs)/market' },
  ],
};

const QUICK_TABS: { key: QuickTab; emoji: string; label: string }[] = [
  { key: 'visitors', emoji: '🏠', label: 'Visitors' },
  { key: 'bills', emoji: '💳', label: 'My Bills' },
  { key: 'society', emoji: '🏢', label: 'Society' },
  { key: 'services', emoji: '🧑‍🔧', label: 'Services' },
];

const YOUR_ACTIONS = [
  { emoji: '🎧', label: 'Helpdesk' },
  { emoji: '📄', label: 'Rental Agreement' },
  { emoji: '💬', label: 'Forum', route: '/society/forum' },
  { emoji: '🪪', label: 'Visit Pass', route: '/visitors/create-visit-pass' },
  { emoji: '🏊', label: 'Amenities', route: '/society/amenities' },
];

export default function MyHoodScreen() {
  const router = useRouter();
  const { data: resident } = useResident();
  const { data: visitors } = useFrequentVisitors();
  const [tab, setTab] = useState<QuickTab>('visitors');
  const flatCode = resident?.flats[0].code ?? 'T-2-610';

  const go = (route?: string) => route && router.push(route as never);

  return (
    <SafeAreaView style={styles.safe} edges={['top']}>
      <HomeHeader flatCode={flatCode} onProfile={() => router.push('/profile')} />
      <ScrollView
        style={styles.flex}
        contentContainerStyle={styles.content}
        showsVerticalScrollIndicator={false}
      >
        <BannerCarousel banners={BANNERS} />

        {/* Segmented quick-action tab row */}
        <View style={styles.quickTabs}>
          {QUICK_TABS.map((t) => {
            const on = t.key === tab;
            return (
              <View
                key={t.key}
                style={[styles.quickTab, on && styles.quickTabOn]}
                onTouchEnd={() => setTab(t.key)}
              >
                <Text style={styles.quickTabEmoji}>{t.emoji}</Text>
                <Text style={[styles.quickTabLabel, on && styles.quickTabLabelOn]}>{t.label}</Text>
              </View>
            );
          })}
        </View>

        <Card style={styles.quickGridCard}>
          <View style={styles.grid}>
            {QUICK[tab].map((a) => (
              <IconTile key={a.label} emoji={a.emoji} label={a.label} onPress={() => go(a.route)} />
            ))}
          </View>
        </Card>

        {/* Visitor pre-approve strip */}
        <Card style={styles.visitorCard}>
          <View style={styles.visitorStrip}>
            <View style={styles.preApprove}>
              <Avatar size={52} glyph="➕" tint={colors.emeraldSoft} />
              <Text style={styles.visitorName} numberOfLines={1}>
                Pre-Appr…
              </Text>
            </View>
            {(visitors ?? []).map((v) => (
              <View key={v.id} style={styles.visitorItem}>
                <Avatar size={52} glyph="🧑" />
                <Text style={styles.visitorName} numberOfLines={1}>
                  {v.name}
                </Text>
              </View>
            ))}
            <View style={styles.visitorItem}>
              <Avatar size={52} glyph="↗️" tint={colors.mist2} />
              <Text style={styles.visitorName}>View All</Text>
            </View>
          </View>
        </Card>

        {/* A pending to-do nudge */}
        <Card style={styles.todoRow} padded={false}>
          <View style={styles.todoInner}>
            <Avatar size={34} glyph="🖼️" tint={colors.mist2} />
            <Text style={styles.todoText}>Add Daily Help</Text>
            <View style={styles.todoDivider} />
            <Text style={styles.todoSub}>Secure Daily Entry</Text>
            <Pill label="Pending" tone="coral" style={{ marginLeft: 6 }} />
            <Text style={styles.todoCta}>Add Now ›</Text>
          </View>
        </Card>

        {/* Your Actions */}
        <SectionLabel
          title="Your Actions"
          action={<Text style={styles.seeAll}>See all</Text>}
        />
        <ScrollView horizontal showsHorizontalScrollIndicator={false}>
          <View style={styles.actionsRow}>
            {YOUR_ACTIONS.map((a) => (
              <IconTile
                key={a.label}
                emoji={a.emoji}
                label={a.label}
                tileColor={colors.paper}
                onPress={() => go(a.route)}
              />
            ))}
          </View>
        </ScrollView>
      </ScrollView>

      <Fab onPress={() => router.push('/visitors/preapprove')} bottom={16} />
    </SafeAreaView>
  );
}

const styles = StyleSheet.create({
  safe: { flex: 1, backgroundColor: colors.mist },
  flex: { flex: 1 },
  content: { paddingHorizontal: spacing.lg, paddingTop: spacing.md, paddingBottom: 90 },

  quickTabs: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    marginTop: spacing.xl,
    marginBottom: -1,
  },
  quickTab: {
    flex: 1,
    alignItems: 'center',
    paddingVertical: spacing.md,
    borderTopLeftRadius: radius.lg,
    borderTopRightRadius: radius.lg,
  },
  quickTabOn: { backgroundColor: colors.paper },
  quickTabEmoji: { fontSize: 28 },
  quickTabLabel: { marginTop: 4, fontFamily: fonts.bodyMedium, fontSize: 13, color: colors.muted },
  quickTabLabelOn: { fontFamily: fonts.bodyBold, color: colors.navyInk },

  quickGridCard: { borderTopLeftRadius: 0 },
  grid: { flexDirection: 'row', flexWrap: 'wrap', gap: spacing.md, rowGap: spacing.lg },

  visitorCard: { marginTop: spacing.lg, paddingVertical: spacing.lg },
  visitorStrip: { flexDirection: 'row', gap: spacing.lg },
  preApprove: { alignItems: 'center', width: 60 },
  visitorItem: { alignItems: 'center', width: 60 },
  visitorName: { marginTop: 6, fontFamily: fonts.body, fontSize: 12, color: colors.text },

  todoRow: { marginTop: spacing.lg },
  todoInner: { flexDirection: 'row', alignItems: 'center', padding: spacing.md, gap: 8 },
  todoText: { fontFamily: fonts.bodySemibold, fontSize: 14, color: colors.navyInk },
  todoDivider: { width: 1, height: 18, backgroundColor: colors.line },
  todoSub: { fontFamily: fonts.body, fontSize: 13, color: colors.muted, flexShrink: 1 },
  todoCta: { marginLeft: 'auto', fontFamily: fonts.bodySemibold, fontSize: 13, color: colors.emeraldDeep },

  seeAll: { fontFamily: fonts.bodySemibold, fontSize: 13, color: colors.muted },
  actionsRow: { flexDirection: 'row', gap: spacing.md, paddingVertical: 4 },
});
