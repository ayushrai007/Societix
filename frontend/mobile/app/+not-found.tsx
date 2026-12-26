import { Link, Stack } from 'expo-router';
import { StyleSheet, Text, View } from 'react-native';
import { colors, fonts, spacing } from '@/theme/tokens';

export default function NotFoundScreen() {
  return (
    <>
      <Stack.Screen options={{ title: 'Oops!' }} />
      <View style={styles.container}>
        <Text style={styles.emoji}>🏚️</Text>
        <Text style={styles.title}>This screen doesn’t exist.</Text>
        <Link href="/my-hood" style={styles.link}>
          <Text style={styles.linkText}>Go to home</Text>
        </Link>
      </View>
    </>
  );
}

const styles = StyleSheet.create({
  container: {
    flex: 1,
    alignItems: 'center',
    justifyContent: 'center',
    padding: spacing.xl,
    backgroundColor: colors.mist,
  },
  emoji: { fontSize: 56, marginBottom: spacing.md },
  title: { fontFamily: fonts.bodyBold, fontSize: 18, color: colors.navyInk },
  link: { marginTop: spacing.lg, paddingVertical: spacing.md },
  linkText: { fontFamily: fonts.bodySemibold, fontSize: 15, color: colors.emeraldDeep },
});
