import { StyleSheet, Text, View, ViewStyle } from 'react-native';
import { colors, fonts } from '@/theme/tokens';

interface Props {
  /** Emoji or initials to show when there is no photo (mocks have no photos). */
  glyph?: string;
  label?: string;
  size?: number;
  tint?: string;
  style?: ViewStyle;
}

export function Avatar({ glyph, label, size = 48, tint = colors.mist2, style }: Props) {
  const initials = !glyph && label ? label.slice(0, 2).toUpperCase() : null;
  return (
    <View
      style={[
        styles.avatar,
        { width: size, height: size, borderRadius: size / 2, backgroundColor: tint },
        style,
      ]}
    >
      {glyph ? (
        <Text style={{ fontSize: size * 0.5 }}>{glyph}</Text>
      ) : (
        <Text style={[styles.initials, { fontSize: size * 0.34 }]}>{initials ?? '🙂'}</Text>
      )}
    </View>
  );
}

const styles = StyleSheet.create({
  avatar: { alignItems: 'center', justifyContent: 'center' },
  initials: { fontFamily: fonts.bodyBold, color: colors.navy },
});
