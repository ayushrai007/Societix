import { ScrollView, StyleSheet, Text, View } from 'react-native';
import { ScreenHeader, Card, Avatar } from '@/components';
import { colors, fonts, radius, spacing } from '@/theme/tokens';
import { formatDateTime } from '@/lib/date';
import { useForumPosts, useResident } from '@/hooks/useData';

export default function ForumScreen() {
  const { data } = useForumPosts();
  const { data: resident } = useResident();

  return (
    <View style={styles.flex}>
      <ScreenHeader title="Forum" />
      <ScrollView contentContainerStyle={styles.content}>
        {/* Composer */}
        <Card style={styles.composer}>
          <Avatar size={38} glyph="🙂" />
          <Text style={styles.composerText}>What’s on your mind?</Text>
          <View style={styles.composerActions}>
            <Text style={styles.composerIcon}>🖼️</Text>
            <Text style={styles.composerIcon}>📊</Text>
            <Text style={styles.composerIcon}>➕</Text>
          </View>
        </Card>

        <View style={styles.newRow}>
          <View style={styles.allChip}>
            <Text style={styles.allText}>All ⌄</Text>
          </View>
          <View style={styles.newItems}>
            <Text style={styles.newItemsText}>📬 {data?.length ?? 0} recent posts ↗</Text>
          </View>
        </View>

        {(data ?? []).map((p) => (
          <Card key={p.id} style={styles.post}>
            <View style={styles.postHead}>
              <Avatar size={40} glyph={p.authorEmoji} />
              <View style={{ flex: 1 }}>
                <Text style={styles.author}>{p.authorName}</Text>
                <Text style={styles.time}>{formatDateTime(p.postedAt)}</Text>
              </View>
              <Text style={styles.dots}>⋮</Text>
            </View>
            <Text style={styles.body}>{p.body}</Text>
            <View style={styles.footer}>
              <Text style={[styles.reaction, p.liked && styles.reactionOn]}>
                {p.liked ? '❤️' : '🤍'} {p.likes}
              </Text>
              <Text style={styles.reaction}>💬 {p.comments}</Text>
              <Text style={styles.reaction}>↗ Share</Text>
              <Text style={styles.views}>👁 {p.views}</Text>
            </View>
            <View style={styles.sayRow}>
              <Avatar size={28} glyph="🙂" />
              <Text style={styles.sayText}>Say something</Text>
            </View>
          </Card>
        ))}
      </ScrollView>
    </View>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1, backgroundColor: colors.mist },
  content: { padding: spacing.lg, gap: spacing.lg },
  composer: { flexDirection: 'row', alignItems: 'center', gap: spacing.md },
  composerText: { flex: 1, fontFamily: fonts.body, fontSize: 15, color: colors.muted },
  composerActions: { flexDirection: 'row', gap: 10, backgroundColor: colors.emeraldSoft, paddingHorizontal: 10, paddingVertical: 6, borderRadius: radius.pill },
  composerIcon: { fontSize: 16 },

  newRow: { flexDirection: 'row', gap: spacing.md, alignItems: 'center' },
  allChip: { paddingHorizontal: 16, paddingVertical: 8, borderRadius: radius.pill, borderWidth: 1, borderColor: colors.emerald },
  allText: { fontFamily: fonts.bodySemibold, fontSize: 14, color: colors.emeraldDeep },
  newItems: { backgroundColor: colors.paper, paddingHorizontal: 14, paddingVertical: 8, borderRadius: radius.pill },
  newItemsText: { fontFamily: fonts.bodySemibold, fontSize: 13.5, color: colors.emeraldDeep },

  post: { gap: spacing.md },
  postHead: { flexDirection: 'row', alignItems: 'center', gap: spacing.md },
  author: { fontFamily: fonts.bodyBold, fontSize: 15, color: colors.navyInk },
  time: { fontFamily: fonts.body, fontSize: 12.5, color: colors.muted2 },
  dots: { fontSize: 20, color: colors.muted2 },
  body: { fontFamily: fonts.body, fontSize: 15, lineHeight: 21, color: colors.text },
  footer: { flexDirection: 'row', alignItems: 'center', gap: spacing.lg, paddingTop: spacing.sm, borderTopWidth: StyleSheet.hairlineWidth, borderTopColor: colors.line },
  reaction: { fontFamily: fonts.bodyMedium, fontSize: 13.5, color: colors.muted },
  reactionOn: { color: colors.coral },
  views: { marginLeft: 'auto', fontFamily: fonts.body, fontSize: 13, color: colors.muted2 },
  sayRow: { flexDirection: 'row', alignItems: 'center', gap: spacing.sm, backgroundColor: colors.mist, borderRadius: radius.pill, paddingHorizontal: spacing.md, paddingVertical: 10 },
  sayText: { fontFamily: fonts.body, fontSize: 14, color: colors.muted2 },
});
