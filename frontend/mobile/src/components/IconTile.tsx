import { Pressable, StyleSheet, Text, View, ViewStyle } from 'react-native';
import { colors, radius, fonts } from '@/theme/tokens';

/**
 * A single action tile: a large emoji glyph on a soft rounded square with a
 * label underneath. Native emoji give the colorful "3D" look from the
 * reference app with zero image assets and full offline support.
 */

interface IconTileProps {
  emoji: string;
  label: string;
  onPress?: () => void;
  tileColor?: string;
  badge?: string;
  size?: number;
}

export function IconTile({
  emoji,
  label,
  onPress,
  tileColor = colors.mist,
  badge,
  size = 58,
}: IconTileProps) {
  return (
    <Pressable
      accessibilityRole="button"
      accessibilityLabel={label}
      onPress={onPress}
      style={({ pressed }) => [styles.wrap, pressed && styles.pressed]}
    >
      <View style={[styles.tile, { width: size, height: size, backgroundColor: tileColor }]}>
        <Text style={[styles.emoji, { fontSize: size * 0.5 }]}>{emoji}</Text>
        {badge ? (
          <View style={styles.badge}>
            <Text style={styles.badgeText}>{badge}</Text>
          </View>
        ) : null}
      </View>
      <Text style={styles.label} numberOfLines={2}>
        {label}
      </Text>
    </Pressable>
  );
}

/** Just the emoji glyph (no tile/label) — for inline use. */
export function ThemedEmoji({ emoji, size = 24 }: { emoji: string; size?: number }) {
  return <Text style={{ fontSize: size }}>{emoji}</Text>;
}

const styles = StyleSheet.create({
  wrap: { alignItems: 'center', width: 72 },
  pressed: { opacity: 0.6 },
  tile: {
    borderRadius: radius.md,
    alignItems: 'center',
    justifyContent: 'center',
  },
  emoji: { textAlign: 'center' },
  label: {
    marginTop: 6,
    fontFamily: fonts.bodyMedium,
    fontSize: 12,
    lineHeight: 15,
    color: colors.text,
    textAlign: 'center',
  },
  badge: {
    position: 'absolute',
    top: -4,
    right: -4,
    minWidth: 18,
    height: 18,
    paddingHorizontal: 4,
    borderRadius: 9,
    backgroundColor: colors.coral,
    alignItems: 'center',
    justifyContent: 'center',
  },
  badgeText: { color: '#fff', fontSize: 10, fontFamily: fonts.bodyBold },
});
