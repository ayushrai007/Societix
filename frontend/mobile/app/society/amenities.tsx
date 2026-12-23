import { useState } from 'react';
import { ScrollView, StyleSheet, Text, View } from 'react-native';
import { ScreenHeader, SegmentedTabs, Card, Pill, EmptyState } from '@/components';
import { colors, fonts, spacing } from '@/theme/tokens';
import { useAmenities, useAmenityClasses } from '@/hooks/useData';

export default function AmenitiesScreen() {
  const [tab, setTab] = useState('amenities');
  const { data: amenities } = useAmenities();
  const { data: classes } = useAmenityClasses();

  return (
    <View style={styles.flex}>
      <ScreenHeader title="Amenities" right={<Text style={styles.bookings}>Bookings</Text>} />
      <View style={styles.tabWrap}>
        <SegmentedTabs
          variant="segmented"
          tabs={[
            { key: 'amenities', label: 'Amenities' },
            { key: 'classes', label: 'Classes' },
          ]}
          active={tab}
          onChange={setTab}
        />
      </View>
      <ScrollView contentContainerStyle={styles.content}>
        {tab === 'amenities' &&
          (amenities?.length ? (
            amenities.map((a) => (
              <Card key={a.id} style={styles.card}>
                <Text style={styles.emoji}>{a.emoji}</Text>
                <View style={{ flex: 1 }}>
                  <Text style={styles.name}>{a.name}</Text>
                  <Text style={styles.meta}>
                    {a.location} · {a.openHours}
                  </Text>
                </View>
                <Pill label={a.paid ? 'Paid' : 'Free'} tone={a.paid ? 'gold' : 'emerald'} />
              </Card>
            ))
          ) : (
            <EmptyState emoji="📋" title="No amenities found" message="All society amenities would show up here" />
          ))}

        {tab === 'classes' &&
          (classes?.length ? (
            classes.map((c) => (
              <Card key={c.id} style={styles.card}>
                <Text style={styles.emoji}>{c.emoji}</Text>
                <View style={{ flex: 1 }}>
                  <Text style={styles.name}>{c.name}</Text>
                  <Text style={styles.meta}>
                    {c.location} · {c.schedule}
                  </Text>
                </View>
              </Card>
            ))
          ) : (
            <EmptyState emoji="🧘" title="No classes yet" message="Society classes will appear here" />
          ))}
      </ScrollView>
    </View>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1, backgroundColor: colors.mist },
  bookings: { fontFamily: fonts.bodySemibold, fontSize: 15, color: colors.navyInk },
  tabWrap: { padding: spacing.lg, paddingBottom: 0 },
  content: { padding: spacing.lg, gap: spacing.md },
  card: { flexDirection: 'row', alignItems: 'center', gap: spacing.md },
  emoji: { fontSize: 30 },
  name: { fontFamily: fonts.bodySemibold, fontSize: 15.5, color: colors.navyInk },
  meta: { fontFamily: fonts.body, fontSize: 13, color: colors.muted, marginTop: 2 },
});
