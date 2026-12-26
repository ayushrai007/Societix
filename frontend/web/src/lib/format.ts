import type { Paise, ISODate } from '@/data/types';

export function formatPaise(minor: Paise, opts: { withDecimals?: boolean; short?: boolean } = {}): string {
  const rupees = minor / 100;
  if (opts.short && Math.abs(rupees) >= 100000) {
    const lakhs = rupees / 100000;
    return `₹${lakhs.toFixed(lakhs >= 10 ? 1 : 2)}L`;
  }
  const withDecimals = opts.withDecimals ?? false;
  return `₹${new Intl.NumberFormat('en-IN', {
    minimumFractionDigits: withDecimals ? 2 : 0,
    maximumFractionDigits: withDecimals ? 2 : 0,
  }).format(rupees)}`;
}

const MONTHS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

export function formatDate(iso: ISODate): string {
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return iso;
  return `${String(d.getDate()).padStart(2, '0')} ${MONTHS[d.getMonth()]} ${d.getFullYear()}`;
}

export function formatDateTime(iso: ISODate): string {
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return iso;
  let h = d.getHours();
  const m = String(d.getMinutes()).padStart(2, '0');
  const ampm = h >= 12 ? 'PM' : 'AM';
  h = h % 12 || 12;
  return `${formatDate(iso)}, ${h}:${m} ${ampm}`;
}
