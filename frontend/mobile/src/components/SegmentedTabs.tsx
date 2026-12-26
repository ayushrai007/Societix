import { Pressable, StyleSheet, Text, View } from 'react-native';
import { colors, fonts, radius } from '@/theme/tokens';

export interface TabItem {
  key: string;
  label: string;
}

interface Props {
  tabs: TabItem[];
  active: string;
  onChange: (key: string) => void;
  /** 'underline' = NoBrokerHood payments style; 'segmented' = pill toggle. */
  variant?: 'underline' | 'segmented';
}

export function SegmentedTabs({ tabs, active, onChange, variant = 'underline' }: Props) {
  if (variant === 'segmented') {
    return (
      <View style={styles.segmentWrap}>
        {tabs.map((t) => {
          const on = t.key === active;
          return (
            <Pressable
              key={t.key}
              onPress={() => onChange(t.key)}
              style={[styles.segment, on && styles.segmentOn]}
              accessibilityRole="tab"
              accessibilityState={{ selected: on }}
            >
              <Text style={[styles.segmentText, on && styles.segmentTextOn]}>{t.label}</Text>
            </Pressable>
          );
        })}
      </View>
    );
  }

  return (
    <View style={styles.underlineWrap}>
      {tabs.map((t) => {
        const on = t.key === active;
        return (
          <Pressable
            key={t.key}
            onPress={() => onChange(t.key)}
            style={styles.underlineTab}
            accessibilityRole="tab"
            accessibilityState={{ selected: on }}
          >
            <Text style={[styles.underlineText, on && styles.underlineTextOn]}>{t.label}</Text>
            <View style={[styles.underline, on && styles.underlineOn]} />
          </Pressable>
        );
      })}
    </View>
  );
}

const styles = StyleSheet.create({
  underlineWrap: {
    flexDirection: 'row',
    backgroundColor: colors.paper,
    borderBottomWidth: StyleSheet.hairlineWidth,
    borderBottomColor: colors.line,
  },
  underlineTab: { flex: 1, alignItems: 'center', paddingTop: 14 },
  underlineText: {
    fontFamily: fonts.bodySemibold,
    fontSize: 14,
    letterSpacing: 0.5,
    color: colors.muted2,
    textTransform: 'uppercase',
  },
  underlineTextOn: { color: colors.navyInk },
  underline: {
    marginTop: 10,
    height: 3,
    width: '70%',
    borderRadius: 2,
    backgroundColor: 'transparent',
  },
  underlineOn: { backgroundColor: colors.coral },

  segmentWrap: {
    flexDirection: 'row',
    backgroundColor: colors.mist2,
    borderRadius: radius.pill,
    padding: 4,
  },
  segment: {
    flex: 1,
    paddingVertical: 10,
    borderRadius: radius.pill,
    alignItems: 'center',
  },
  segmentOn: { backgroundColor: colors.paper },
  segmentText: { fontFamily: fonts.bodySemibold, fontSize: 14, color: colors.muted },
  segmentTextOn: { color: colors.navyInk },
});
