import type { Paise } from '@/data/types';

/** Format integer paise as Indian rupees, e.g. 427500 → "₹ 4,275.00". */
export function formatPaise(minor: Paise, opts: { withDecimals?: boolean } = {}): string {
  const withDecimals = opts.withDecimals ?? true;
  const rupees = minor / 100;
  const formatted = new Intl.NumberFormat('en-IN', {
    minimumFractionDigits: withDecimals ? 2 : 0,
    maximumFractionDigits: withDecimals ? 2 : 0,
  }).format(rupees);
  return `₹ ${formatted}`;
}
