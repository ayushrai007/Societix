import { useState } from 'react';
import { Pressable, ScrollView, StyleSheet, Text, View } from 'react-native';
import { ScreenHeader, Card, Pill } from '@/components';
import { colors, fonts, radius, spacing } from '@/theme/tokens';
import { formatDateTime } from '@/lib/date';
import { useNotices } from '@/hooks/useData';

export default function NoticesScreen() {
  const { data } = useNotices();
  const [filter, setFilter] = useState<'all' | 'unread' | 'saved'>('all');

  const notices = (data ?? []).filter((n) =>
    filter === 'unread' ? n.unread : filter === 'saved' ? n.saved : true,
  );
  const unreadCount = (data ?? []).filter((n) => n.unread).length;
  const savedCount = (data ?? []).filter((n) => n.saved).length;

  return (
    <View style={styles.flex}>
      <ScreenHeader title="Notice Board" right={<Text style={styles.search}>🔍</Text>} />
      <ScrollView contentContainerStyle={styles.content}>
        <View style={styles.filters}>
          <FilterChip label="Unread" count={unreadCount} on={filter === 'unread'} onPress={() => setFilter(filter === 'unread' ? 'all' : 'unread')} />
          <FilterChip label="Saved" count={savedCount} on={filter === 'saved'} onPress={() => setFilter(filter === 'saved' ? 'all' : 'saved')} />
          <View style={styles.categoryChip}>
            <Text style={styles.categoryText}>Notice Category ⌄</Text>
          </View>
        </View>

        {notices.map((n) => (
          <Card key={n.id} style={styles.card} padded={false}>
            <View style={styles.accent} />
            <View style={styles.cardBody}>
              <View style={styles.cardHead}>
                {n.isAd ? <Pill label="Ad" tone="neutral" /> : <Pill label={n.category} tone="emerald" />}
                <Text style={styles.save}>{n.saved ? '🔖' : '📑'}</Text>
              </View>
              <Text style={styles.title}>{n.title}</Text>
              <Text style={styles.body} numberOfLines={3}>
                {n.body}
              </Text>
              <Text style={styles.time}>{formatDateTime(n.postedAt)}</Text>
            </View>
          </Card>
        ))}
      </ScrollView>
    </View>
  );
}

function FilterChip({ label, count, on, onPress }: { label: string; count: number; on: boolean; onPress: () => void }) {
  return (
    <Pressable onPress={onPress} style={[styles.filterChip, on && styles.filterChipOn]}>
      <Text style={[styles.filterText, on && styles.filterTextOn]}>{label}</Text>
      <View style={styles.countBadge}>
        <Text style={styles.countText}>{count}</Text>
      </View>
    </Pressable>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1, backgroundColor: colors.mist },
  search: { fontSize: 18 },
  content: { padding: spacing.lg, gap: spacing.lg },
  filters: { flexDirection: 'row', gap: spacing.sm, flexWrap: 'wrap' },
  filterChip: { flexDirection: 'row', alignItems: 'center', gap: 6, paddingHorizontal: 14, paddingVertical: 10, borderRadius: radius.md, borderWidth: 1, borderColor: colors.line, backgroundColor: colors.paper },
  filterChipOn: { borderColor: colors.emerald, backgroundColor: colors.emeraldSoft },
  filterText: { fontFamily: fonts.bodyMedium, fontSize: 14, color: colors.muted },
  filterTextOn: { color: colors.emeraldDeep },
  countBadge: { backgroundColor: colors.mist2, borderRadius: 10, minWidth: 20, paddingHorizontal: 5, alignItems: 'center' },
  countText: { fontFamily: fonts.bodySemibold, fontSize: 12, color: colors.muted },
  categoryChip: { paddingHorizontal: 14, paddingVertical: 10, borderRadius: radius.md, borderWidth: 1, borderColor: colors.line, backgroundColor: colors.paper },
  categoryText: { fontFamily: fonts.bodyMedium, fontSize: 14, color: colors.muted },

  card: { flexDirection: 'row', overflow: 'hidden' },
  accent: { width: 4, backgroundColor: colors.emerald },
  cardBody: { flex: 1, padding: spacing.lg },
  cardHead: { flexDirection: 'row', justifyContent: 'space-between', alignItems: 'center', marginBottom: spacing.sm },
  save: { fontSize: 18 },
  title: { fontFamily: fonts.bodyBold, fontSize: 16, color: colors.navyInk },
  body: { fontFamily: fonts.body, fontSize: 14, lineHeight: 20, color: colors.muted, marginTop: 6 },
  time: { fontFamily: fonts.body, fontSize: 12.5, color: colors.muted2, marginTop: spacing.md },
});
