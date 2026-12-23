import { useState } from 'react';
import { StyleSheet, View } from 'react-native';
import { useRouter } from 'expo-router';
import { ScreenHeader, SegmentedTabs, EmptyState } from '@/components';
import { colors } from '@/theme/tokens';
import { useGatePasses } from '@/hooks/useData';

export default function GatePassesScreen() {
  const router = useRouter();
  const [tab, setTab] = useState('received');
  const { data } = useGatePasses();
  const passes = (data ?? []).filter((p) => p.direction === tab);

  return (
    <View style={styles.flex}>
      <ScreenHeader title="Gate Passes" />
      <SegmentedTabs
        tabs={[
          { key: 'received', label: 'Gate Pass Received' },
          { key: 'given', label: 'Gate Pass Given' },
        ]}
        active={tab}
        onChange={setTab}
      />
      {passes.length === 0 ? (
        <EmptyState
          emoji="🧍"
          title="Don't wait for approval"
          message="Ask pre-approval and receive invite pass to make your visit hassle free"
          ctaLabel="Request visit pass"
          onCta={() => router.push('/visitors/create-visit-pass')}
        />
      ) : null}
    </View>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1, backgroundColor: colors.mist },
});
