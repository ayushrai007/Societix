import { SafeAreaView } from 'react-native-safe-area-context';
import { StyleSheet, Text, View } from 'react-native';
import { EmptyState } from '@/components';
import { colors, fonts, spacing } from '@/theme/tokens';

export default function MarketScreen() {
  return (
    <SafeAreaView style={styles.safe} edges={['top']}>
      <View style={styles.header}>
        <Text style={styles.title}>Market Place</Text>
        <Text style={styles.subtitle}>Buy, sell and rent within your society</Text>
      </View>
      <EmptyState
        emoji="🛍️"
        title="No listings yet"
        message="Neighbour-to-neighbour listings will show up here. List an item to get started."
        ctaLabel="Create a listing"
      />
    </SafeAreaView>
  );
}

const styles = StyleSheet.create({
  safe: { flex: 1, backgroundColor: colors.mist },
  header: { paddingHorizontal: spacing.lg, paddingTop: spacing.md, paddingBottom: spacing.sm },
  title: { fontFamily: fonts.display, fontSize: 28, color: colors.navy },
  subtitle: { fontFamily: fonts.body, fontSize: 14, color: colors.muted, marginTop: 4 },
});
