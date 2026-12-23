import { useState } from 'react';
import {
  NativeScrollEvent,
  NativeSyntheticEvent,
  ScrollView,
  StyleSheet,
  Text,
  View,
  useWindowDimensions,
} from 'react-native';
import { LinearChip } from './LinearChip';
import { colors, fonts, radius, spacing } from '@/theme/tokens';

export interface Banner {
  id: string;
  title: string;
  subtitle: string;
  chips?: string[];
  bg: string;
  emoji: string;
}

interface Props {
  banners: Banner[];
}

/** Horizontally paged promo banner carousel with dots (home screens). */
export function BannerCarousel({ banners }: Props) {
  const { width } = useWindowDimensions();
  const cardWidth = Math.min(width, 520) - spacing.lg * 2;
  const [index, setIndex] = useState(0);

  const onScroll = (e: NativeSyntheticEvent<NativeScrollEvent>) => {
    const i = Math.round(e.nativeEvent.contentOffset.x / (cardWidth + spacing.md));
    if (i !== index) setIndex(i);
  };

  return (
    <View>
      <ScrollView
        horizontal
        pagingEnabled
        snapToInterval={cardWidth + spacing.md}
        decelerationRate="fast"
        showsHorizontalScrollIndicator={false}
        onScroll={onScroll}
        scrollEventThrottle={16}
      >
        {banners.map((b) => (
          <View key={b.id} style={[styles.card, { width: cardWidth, backgroundColor: b.bg }]}>
            <View style={styles.textCol}>
              <Text style={styles.title}>{b.title}</Text>
              <Text style={styles.subtitle}>{b.subtitle}</Text>
              {b.chips?.length ? (
                <View style={styles.chips}>
                  {b.chips.map((c) => (
                    <LinearChip key={c} label={c} />
                  ))}
                </View>
              ) : null}
            </View>
            <Text style={styles.emoji}>{b.emoji}</Text>
          </View>
        ))}
      </ScrollView>
      <View style={styles.dots}>
        {banners.map((b, i) => (
          <View key={b.id} style={[styles.dot, i === index && styles.dotOn]} />
        ))}
      </View>
    </View>
  );
}

const styles = StyleSheet.create({
  card: {
    marginRight: spacing.md,
    borderRadius: radius.xl,
    padding: spacing.xl,
    minHeight: 160,
    flexDirection: 'row',
    alignItems: 'center',
    overflow: 'hidden',
  },
  textCol: { flex: 1, paddingRight: spacing.sm },
  title: { fontFamily: fonts.display, fontSize: 22, lineHeight: 26, color: '#fff' },
  subtitle: { fontFamily: fonts.body, fontSize: 13.5, color: 'rgba(255,255,255,0.9)', marginTop: 6 },
  chips: { flexDirection: 'row', gap: 8, marginTop: 14 },
  emoji: { fontSize: 64 },
  dots: { flexDirection: 'row', justifyContent: 'center', gap: 6, marginTop: spacing.md },
  dot: { width: 7, height: 7, borderRadius: 4, backgroundColor: colors.lineStrong },
  dotOn: { width: 18, backgroundColor: colors.emerald },
});
