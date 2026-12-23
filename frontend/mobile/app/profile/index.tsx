import { ScrollView, StyleSheet, Text, View } from 'react-native';
import { useRouter } from 'expo-router';
import { ScreenHeader, Card, ListRow, Pill, Avatar, SectionLabel, IconTile } from '@/components';
import { colors, fonts, radius, spacing } from '@/theme/tokens';
import { useResident } from '@/hooks/useData';

export default function ProfileScreen() {
  const router = useRouter();
  const { data: resident } = useResident();
  const flat = resident?.flats[0];

  return (
    <View style={styles.flex}>
      <ScreenHeader title="Profile" right={<Text style={styles.bell}>🔔</Text>} />
      <ScrollView contentContainerStyle={styles.content}>
        {/* Identity card */}
        <Card style={styles.idCard}>
          <Avatar size={64} glyph="👤" />
          <View style={{ flex: 1 }}>
            <Text style={styles.name}>{resident?.name}</Text>
            <Text style={styles.phone}>{resident?.phone}</Text>
            <Text style={styles.edit}>✎ Edit</Text>
          </View>
          <View style={styles.rewards}>
            <Text style={styles.trophy}>🏆 {resident?.rewards ?? 0}</Text>
            <Text style={styles.rewardsLabel}>Rewards</Text>
          </View>
        </Card>

        {/* My Flats */}
        <SectionLabel title="My Flats" action={<Text style={styles.manage}>＋ Add/Manage flat</Text>} />
        {flat ? (
          <Card style={styles.flatCard}>
            <View style={styles.familyTag}>
              <Text style={styles.familyTagText}>🏠 Family</Text>
            </View>
            <View style={styles.flatHead}>
              <View style={{ flex: 1 }}>
                <Text style={styles.flatCode}>{flat.code}</Text>
                <Text style={styles.flatSociety} numberOfLines={1}>
                  {flat.societyName}
                </Text>
              </View>
              <View style={styles.passBox}>
                <Text style={styles.passLabel}>PASSCODE</Text>
                <Text style={styles.passValue}>{flat.passcode}</Text>
              </View>
            </View>

            <View style={styles.flatGrid}>
              <View style={styles.flatCell}>
                <Text style={styles.cellTitle}>{resident?.familyMembers.length} Family</Text>
                <Text style={styles.cellSub} numberOfLines={1}>
                  {resident?.familyMembers[0]?.name ?? 'Add members'}
                </Text>
              </View>
              <View style={styles.flatCell}>
                <Text style={styles.cellTitle}>{resident?.dailyHelps.length} Daily Help</Text>
                <Text style={styles.cellSub} numberOfLines={1}>
                  {resident?.dailyHelps[0]?.name ?? 'Add help'}
                </Text>
              </View>
            </View>
            <View style={styles.dashedRow}>
              <View style={styles.dashed}>
                <Text style={styles.dashedText}>🚗 Add Vehicles</Text>
              </View>
              <View style={styles.dashed}>
                <Text style={styles.dashedText}>🐾 Add Pets</Text>
              </View>
            </View>
            <View style={styles.docsRow}>
              <Text style={styles.docsText}>Documents</Text>
              <Text style={styles.docsIcon}>📄</Text>
            </View>
          </Card>
        ) : null}

        {/* Marketplace */}
        <SectionLabel title="Marketplace Listing and Orders" />
        <Card>
          <View style={styles.marketRow}>
            <IconTile emoji="🧾" label="Orders" tileColor={colors.coralSoft} />
            <IconTile emoji="🏷️" label="Listing" tileColor={colors.coralSoft} />
            <IconTile emoji="💬" label="Messages" tileColor={colors.coralSoft} />
          </View>
        </Card>

        {/* Settings */}
        <SectionLabel title="Settings and IVR" />
        <Card padded={false} style={styles.list}>
          <ListRow title="Mobile Intercom (IVR)" leadingEmoji="📞" onPress={() => {}} />
          <ListRow title="Notification Settings" leadingEmoji="🔔" onPress={() => {}} />
          <ListRow title="Privacy & Data" leadingEmoji="🔒" onPress={() => router.push('/privacy/data-controls')} />
          <ListRow title="Change Password" leadingEmoji="🔑" onPress={() => {}} />
          <ListRow title="Plans" leadingEmoji="👑" onPress={() => {}} />
        </Card>

        {/* Support */}
        <SectionLabel title="Support & Help" />
        <Card padded={false} style={styles.list}>
          <ListRow title="Society Related Issues" leadingEmoji="🎧" onPress={() => {}} />
          <ListRow title="Service Booking Issues" leadingEmoji="🔧" onPress={() => {}} />
          <ListRow title="App Related Issues" leadingEmoji="📱" onPress={() => {}} />
          <ListRow title="Account approval status" leadingEmoji="⏳" onPress={() => router.push('/(auth)/approval-pending')} />
        </Card>
      </ScrollView>
    </View>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1, backgroundColor: colors.mist },
  bell: { fontSize: 18 },
  content: { padding: spacing.lg, paddingBottom: spacing['4xl'] },

  idCard: { flexDirection: 'row', alignItems: 'center', gap: spacing.md },
  name: { fontFamily: fonts.bodyBold, fontSize: 18, color: colors.navyInk },
  phone: { fontFamily: fonts.body, fontSize: 14, color: colors.muted, marginTop: 2 },
  edit: { fontFamily: fonts.bodySemibold, fontSize: 13, color: colors.emeraldDeep, marginTop: 4 },
  rewards: { alignItems: 'center', borderLeftWidth: 1, borderLeftColor: colors.line, paddingLeft: spacing.md },
  trophy: { fontFamily: fonts.bodyBold, fontSize: 16, color: colors.navyInk },
  rewardsLabel: { fontFamily: fonts.body, fontSize: 12, color: colors.muted },

  manage: { fontFamily: fonts.bodySemibold, fontSize: 13, color: colors.emeraldDeep },
  flatCard: { gap: spacing.md },
  familyTag: { alignSelf: 'center', backgroundColor: '#efe7fb', paddingHorizontal: 16, paddingVertical: 6, borderRadius: radius.pill, marginTop: -spacing.lg - 6 },
  familyTagText: { fontFamily: fonts.bodySemibold, fontSize: 13, color: '#6b3fc4' },
  flatHead: { flexDirection: 'row', alignItems: 'flex-start', gap: spacing.md },
  flatCode: { fontFamily: fonts.bodyBold, fontSize: 20, color: colors.navyInk },
  flatSociety: { fontFamily: fonts.body, fontSize: 13, color: colors.muted, marginTop: 2 },
  passBox: { backgroundColor: colors.emeraldSoft, borderRadius: radius.md, paddingHorizontal: 14, paddingVertical: 8, alignItems: 'center' },
  passLabel: { fontFamily: fonts.bodySemibold, fontSize: 10, letterSpacing: 1, color: colors.emeraldDeep },
  passValue: { fontFamily: fonts.bodyBold, fontSize: 18, color: colors.navyInk },

  flatGrid: { flexDirection: 'row', gap: spacing.md },
  flatCell: { flex: 1, borderWidth: 1, borderColor: colors.line, borderRadius: radius.md, padding: spacing.md },
  cellTitle: { fontFamily: fonts.bodySemibold, fontSize: 14, color: colors.navyInk },
  cellSub: { fontFamily: fonts.body, fontSize: 12.5, color: colors.muted, marginTop: 2 },
  dashedRow: { flexDirection: 'row', gap: spacing.md },
  dashed: { flex: 1, borderWidth: 1.5, borderStyle: 'dashed', borderColor: colors.coral, borderRadius: radius.md, paddingVertical: 14, alignItems: 'center' },
  dashedText: { fontFamily: fonts.bodyMedium, fontSize: 13.5, color: colors.muted },
  docsRow: { flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', borderWidth: 1, borderColor: colors.line, borderRadius: radius.md, padding: spacing.lg },
  docsText: { fontFamily: fonts.bodySemibold, fontSize: 14.5, color: colors.navyInk },
  docsIcon: { fontSize: 18 },

  marketRow: { flexDirection: 'row', justifyContent: 'space-around' },
  list: { overflow: 'hidden' },
});
