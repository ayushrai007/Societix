import { StyleSheet, Text, View } from 'react-native';
import { useRouter } from 'expo-router';
import { SafeAreaView } from 'react-native-safe-area-context';
import { Button } from '@/components';
import { colors, fonts, spacing } from '@/theme/tokens';

export default function ApprovalPendingScreen() {
  const router = useRouter();
  return (
    <SafeAreaView style={styles.safe} edges={['top', 'bottom']}>
      <View style={styles.content}>
        <View style={styles.art}>
          <Text style={styles.artEmoji}>⏳</Text>
        </View>
        <Text style={styles.title}>Account approval pending</Text>
        <Text style={styles.body}>
          Your account will be activated once your society admin approves it. Approvals typically
          take 1–2 days. If it’s taking longer, please contact your admin using the button below.
        </Text>

        <Button label="Send a Reminder" style={styles.cta} />
        <Button label="Check Status" variant="ghost" style={styles.ctaGhost} onPress={() => router.back()} />
      </View>
    </SafeAreaView>
  );
}

const styles = StyleSheet.create({
  safe: { flex: 1, backgroundColor: colors.mist },
  content: { flex: 1, justifyContent: 'center', paddingHorizontal: spacing.xl },
  art: { width: 160, height: 160, borderRadius: 80, backgroundColor: colors.mist2, alignItems: 'center', justifyContent: 'center', alignSelf: 'center', marginBottom: spacing.xl },
  artEmoji: { fontSize: 76 },
  title: { fontFamily: fonts.bodyBold, fontSize: 24, color: colors.navyInk, textAlign: 'center' },
  body: { fontFamily: fonts.body, fontSize: 15, lineHeight: 22, color: colors.muted, textAlign: 'center', marginTop: spacing.md },
  cta: { marginTop: spacing['3xl'] },
  ctaGhost: { marginTop: spacing.md },
});
