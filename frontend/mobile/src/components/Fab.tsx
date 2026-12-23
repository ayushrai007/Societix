import { Pressable, StyleSheet, Text } from 'react-native';
import { colors, shadow } from '@/theme/tokens';

interface Props {
  onPress?: () => void;
  icon?: string;
  bottom?: number;
}

/** The coral round "+" FAB from the reference app. */
export function Fab({ onPress, icon = '+', bottom = 24 }: Props) {
  return (
    <Pressable
      accessibilityRole="button"
      accessibilityLabel="Create"
      onPress={onPress}
      style={({ pressed }) => [styles.fab, { bottom }, shadow.md, pressed && styles.pressed]}
    >
      <Text style={styles.icon}>{icon}</Text>
    </Pressable>
  );
}

const styles = StyleSheet.create({
  fab: {
    position: 'absolute',
    right: 20,
    width: 58,
    height: 58,
    borderRadius: 29,
    backgroundColor: colors.coral,
    alignItems: 'center',
    justifyContent: 'center',
  },
  pressed: { opacity: 0.9, transform: [{ scale: 0.96 }] },
  icon: { color: '#fff', fontSize: 34, lineHeight: 38, marginTop: -2 },
});
