import { useState } from 'react';
import { Pressable, ScrollView, StyleSheet, Text, TextInput, View } from 'react-native';
import { useRouter } from 'expo-router';
import { SafeAreaView } from 'react-native-safe-area-context';
import { Button, SegmentedTabs } from '@/components';
import { colors, fonts, radius, spacing } from '@/theme/tokens';
import { useCreateInvite } from '@/hooks/useData';
import { useResident } from '@/hooks/useData';
import type { InviteDuration, VisitorCategory } from '@/data/types';

const CATEGORIES: { key: VisitorCategory; emoji: string }[] = [
  { key: 'guest', emoji: '🛋️' },
  { key: 'cake', emoji: '🎂' },
  { key: 'food', emoji: '🍱' },
  { key: 'gaming', emoji: '🎮' },
  { key: 'party', emoji: '🎉' },
  { key: 'movie', emoji: '🍿' },
  { key: 'cab', emoji: '🚕' },
  { key: 'delivery', emoji: '📦' },
];

export default function PreApproveScreen() {
  const router = useRouter();
  const { data: resident } = useResident();
  const createInvite = useCreateInvite();

  const [duration, setDuration] = useState<InviteDuration>('one_day');
  const [category, setCategory] = useState<VisitorCategory>('guest');
  const [guest, setGuest] = useState('');
  const [isPrivate, setIsPrivate] = useState(false);

  const createdBy = resident?.name ?? 'You';
  const canCreate = guest.trim().length > 0;

  const onCreate = async () => {
    const invite = await createInvite.mutateAsync({
      guestName: guest.trim(),
      category,
      duration,
      visitDate: new Date().toISOString().slice(0, 10),
      isPrivate,
    });
    router.replace({ pathname: '/visitors/invite-pass', params: { id: invite.id, code: invite.code, token: invite.token, guest: invite.guestName } });
  };

  return (
    <SafeAreaView style={styles.safe} edges={['top', 'bottom']}>
      <Pressable style={styles.close} onPress={() => router.back()} hitSlop={12}>
        <Text style={styles.closeText}>✕</Text>
      </Pressable>

      <ScrollView contentContainerStyle={styles.scroll} showsVerticalScrollIndicator={false}>
        <Text style={styles.hello}>Hello!</Text>
        <Text style={styles.heading}>{createdBy} has invited you!</Text>

        <View style={styles.sheet}>
          <SegmentedTabs
            variant="segmented"
            tabs={[
              { key: 'one_day', label: 'One Day' },
              { key: 'long_duration', label: 'Long Duration' },
            ]}
            active={duration}
            onChange={(k) => setDuration(k as InviteDuration)}
          />

          <ScrollView horizontal showsHorizontalScrollIndicator={false} style={styles.catRow}>
            {CATEGORIES.map((c) => {
              const on = c.key === category;
              return (
                <Pressable key={c.key} onPress={() => setCategory(c.key)} style={[styles.cat, on && styles.catOn]}>
                  <Text style={styles.catEmoji}>{c.emoji}</Text>
                  {on ? <Text style={styles.catCheck}>✓</Text> : null}
                </Pressable>
              );
            })}
          </ScrollView>

          <Text style={styles.fieldLabel}>GUEST</Text>
          <TextInput
            value={guest}
            onChangeText={setGuest}
            placeholder="Add guest name"
            placeholderTextColor={colors.muted2}
            style={styles.input}
          />

          <Text style={styles.fieldLabel}>DATE</Text>
          <View style={styles.input}>
            <Text style={styles.inputText}>Today</Text>
            <Text style={styles.caret}>⌄</Text>
          </View>

          <Pressable style={styles.privateRow} onPress={() => setIsPrivate((p) => !p)}>
            <View style={[styles.checkbox, isPrivate && styles.checkboxOn]}>
              {isPrivate ? <Text style={styles.checkboxTick}>✓</Text> : null}
            </View>
            <View>
              <Text style={styles.privateTitle}>MAKE IT PRIVATE</Text>
              <Text style={styles.privateSub}>Don't notify others about this visit</Text>
            </View>
          </Pressable>

          <Button
            label="Create Invite"
            onPress={onCreate}
            disabled={!canCreate}
            loading={createInvite.isPending}
            style={{ marginTop: spacing.lg }}
          />
        </View>
      </ScrollView>
    </SafeAreaView>
  );
}

const styles = StyleSheet.create({
  safe: { flex: 1, backgroundColor: colors.emeraldSoft },
  close: { alignSelf: 'flex-end', padding: spacing.lg },
  closeText: { fontSize: 24, color: colors.navyInk },
  scroll: { paddingHorizontal: spacing.lg, paddingBottom: spacing.xl },
  hello: { fontFamily: fonts.display, fontSize: 28, color: colors.navyInk, opacity: 0.7 },
  heading: { fontFamily: fonts.display, fontSize: 40, lineHeight: 44, color: colors.navyInk, marginBottom: spacing.xl },

  sheet: { backgroundColor: colors.paper, borderRadius: radius.xl, padding: spacing.lg, gap: spacing.md },
  catRow: { marginTop: spacing.sm },
  cat: { width: 62, height: 62, borderRadius: radius.md, backgroundColor: colors.mist, alignItems: 'center', justifyContent: 'center', marginRight: spacing.sm },
  catOn: { borderWidth: 2, borderColor: colors.emerald, backgroundColor: colors.emeraldSoft },
  catEmoji: { fontSize: 30 },
  catCheck: { position: 'absolute', bottom: 3, right: 5, color: colors.emerald, fontSize: 12, fontFamily: fonts.bodyBold },

  fieldLabel: { fontFamily: fonts.bodySemibold, fontSize: 12, letterSpacing: 0.8, color: colors.muted2, marginTop: spacing.sm },
  input: {
    flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between',
    borderWidth: 1, borderColor: colors.line, borderRadius: radius.md,
    paddingHorizontal: spacing.lg, height: 54, backgroundColor: colors.paper,
    fontFamily: fonts.body, fontSize: 16, color: colors.navyInk,
  },
  inputText: { fontFamily: fonts.body, fontSize: 16, color: colors.navyInk },
  caret: { fontSize: 18, color: colors.muted },

  privateRow: { flexDirection: 'row', alignItems: 'center', gap: spacing.md, backgroundColor: colors.mist2, borderRadius: radius.md, padding: spacing.lg, marginTop: spacing.sm },
  checkbox: { width: 26, height: 26, borderRadius: 8, borderWidth: 2, borderColor: colors.muted2, alignItems: 'center', justifyContent: 'center' },
  checkboxOn: { backgroundColor: colors.emerald, borderColor: colors.emerald },
  checkboxTick: { color: '#fff', fontFamily: fonts.bodyBold, fontSize: 14 },
  privateTitle: { fontFamily: fonts.bodySemibold, fontSize: 13, letterSpacing: 0.6, color: colors.muted },
  privateSub: { fontFamily: fonts.body, fontSize: 13, color: colors.muted },
});
