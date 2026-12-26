import { StyleSheet, Text, View } from 'react-native';
import { fonts, radius } from '@/theme/tokens';

/** A translucent pill chip used on top of colored banners. */
export function LinearChip({ label }: { label: string }) {
  return (
    <View style={styles.chip}>
      <Text style={styles.text}>{label}</Text>
    </View>
  );
}

const styles = StyleSheet.create({
  chip: {
    backgroundColor: 'rgba(255,255,255,0.22)',
    paddingHorizontal: 14,
    paddingVertical: 7,
    borderRadius: radius.pill,
  },
  text: { color: '#fff', fontFamily: fonts.bodySemibold, fontSize: 13 },
});
