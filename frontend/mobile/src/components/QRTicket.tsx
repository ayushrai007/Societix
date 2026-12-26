import { StyleSheet, Text, View } from 'react-native';
import QRCode from 'react-native-qrcode-svg';
import { colors, fonts, radius, shadow } from '@/theme/tokens';

interface Props {
  value: string;
  code: string;
}

/**
 * The QR invite pass "ticket": a white rounded card holding the QR with the
 * Societix mark in the center, a side-notch ticket silhouette, and the big
 * numeric code underneath (matches the reference invite screen).
 */
export function QRTicket({ value, code }: Props) {
  return (
    <View style={[styles.ticket, shadow.md]}>
      <View style={styles.qrWrap}>
        <QRCode
          value={value}
          size={200}
          color={colors.navyInk}
          backgroundColor="#fff"
          logoBackgroundColor={colors.coral}
        />
      </View>
      {/* ticket notches */}
      <View style={[styles.notch, styles.notchLeft]} />
      <View style={[styles.notch, styles.notchRight]} />
      <Text style={styles.code}>{formatCode(code)}</Text>
    </View>
  );
}

function formatCode(code: string): string {
  return code.split('').join(' ');
}

const styles = StyleSheet.create({
  ticket: {
    backgroundColor: '#fff',
    borderRadius: radius.xl,
    paddingVertical: 28,
    paddingHorizontal: 24,
    alignItems: 'center',
    alignSelf: 'center',
  },
  qrWrap: { padding: 8, backgroundColor: '#fff', borderRadius: radius.md },
  notch: {
    position: 'absolute',
    width: 28,
    height: 28,
    borderRadius: 14,
    backgroundColor: colors.mist,
    bottom: 78,
  },
  notchLeft: { left: -14 },
  notchRight: { right: -14 },
  code: {
    marginTop: 22,
    fontFamily: fonts.display,
    fontSize: 40,
    letterSpacing: 2,
    color: colors.navyInk,
  },
});
