import type { CSSProperties } from 'react';

/** Thin line icons (inline SVG, 1.8 stroke) matching the dashboard sidebar style. */

type P = { size?: number; color?: string; style?: CSSProperties };

const base = (size: number, color: string): React.SVGProps<SVGSVGElement> => ({
  width: size,
  height: size,
  viewBox: '0 0 24 24',
  fill: 'none',
  stroke: color,
  strokeWidth: 1.8,
  strokeLinecap: 'round',
  strokeLinejoin: 'round',
});

export function IconGrid({ size = 20, color = 'currentColor', style }: P) {
  return (
    <svg {...base(size, color)} style={style}>
      <rect x="3" y="3" width="7" height="7" rx="1.5" />
      <rect x="14" y="3" width="7" height="4" rx="1.5" />
      <rect x="14" y="10" width="7" height="11" rx="1.5" />
      <rect x="3" y="13" width="7" height="8" rx="1.5" />
    </svg>
  );
}
export function IconResidents({ size = 20, color = 'currentColor', style }: P) {
  return (
    <svg {...base(size, color)} style={style}>
      <circle cx="9" cy="8" r="3.2" />
      <path d="M3.5 19a5.5 5.5 0 0 1 11 0" />
      <path d="M16 6.2a3 3 0 0 1 0 5.6M18.5 19a5 5 0 0 0-3-4.6" />
    </svg>
  );
}
export function IconVisitor({ size = 20, color = 'currentColor', style }: P) {
  return (
    <svg {...base(size, color)} style={style}>
      <circle cx="12" cy="8" r="3.4" />
      <path d="M5.5 20a6.5 6.5 0 0 1 13 0" />
    </svg>
  );
}
export function IconShield({ size = 20, color = 'currentColor', style }: P) {
  return (
    <svg {...base(size, color)} style={style}>
      <path d="M12 3l7 2.5V11c0 5-3.4 8.3-7 9.5C8.4 19.3 5 16 5 11V5.5L12 3z" />
      <path d="m9.5 11.5 1.8 1.8 3.4-3.6" />
    </svg>
  );
}
export function IconWallet({ size = 20, color = 'currentColor', style }: P) {
  return (
    <svg {...base(size, color)} style={style}>
      <rect x="3" y="6" width="18" height="13" rx="2.5" />
      <path d="M3 10h18" />
      <circle cx="16.5" cy="14" r="1.1" fill={color} stroke="none" />
    </svg>
  );
}
export function IconChat({ size = 20, color = 'currentColor', style }: P) {
  return (
    <svg {...base(size, color)} style={style}>
      <path d="M4 5h16v11H9l-4 3.5V16H4z" />
    </svg>
  );
}
export function IconClipboard({ size = 20, color = 'currentColor', style }: P) {
  return (
    <svg {...base(size, color)} style={style}>
      <rect x="5" y="4" width="14" height="17" rx="2" />
      <path d="M9 4.5A1.5 1.5 0 0 1 10.5 3h3A1.5 1.5 0 0 1 15 4.5V6H9z" />
      <path d="M8.5 11h7M8.5 15h5" />
    </svg>
  );
}
export function IconBuilding({ size = 20, color = 'currentColor', style }: P) {
  return (
    <svg {...base(size, color)} style={style}>
      <rect x="5" y="3" width="14" height="18" rx="1.5" />
      <path d="M9 7h2M13 7h2M9 11h2M13 11h2M9 15h2M13 15h2" />
    </svg>
  );
}
export function IconSettings({ size = 20, color = 'currentColor', style }: P) {
  return (
    <svg {...base(size, color)} style={style}>
      <circle cx="12" cy="12" r="3" />
      <path d="M12 2.5v2M12 19.5v2M4.5 12h-2M21.5 12h-2M5.6 5.6l1.4 1.4M17 17l1.4 1.4M18.4 5.6 17 7M7 17l-1.4 1.4" />
    </svg>
  );
}
export function IconBell({ size = 20, color = 'currentColor', style }: P) {
  return (
    <svg {...base(size, color)} style={style}>
      <path d="M6 9a6 6 0 0 1 12 0c0 5 2 6 2 6H4s2-1 2-6" />
      <path d="M10 20a2 2 0 0 0 4 0" />
    </svg>
  );
}
export function IconSearch({ size = 18, color = 'currentColor', style }: P) {
  return (
    <svg {...base(size, color)} style={style}>
      <circle cx="11" cy="11" r="6.5" />
      <path d="m20 20-3.5-3.5" />
    </svg>
  );
}
export function IconChevron({ size = 18, color = 'currentColor', style }: P) {
  return (
    <svg {...base(size, color)} style={style}>
      <path d="m9 6 6 6-6 6" />
    </svg>
  );
}
export function IconVote({ size = 20, color = 'currentColor', style }: P) {
  return (
    <svg {...base(size, color)} style={style}>
      <path d="M4 20h16M6 20V10l6-4 6 4v10" />
      <path d="m10 13 1.5 1.5L15 11" />
    </svg>
  );
}
export function IconLock({ size = 20, color = 'currentColor', style }: P) {
  return (
    <svg {...base(size, color)} style={style}>
      <rect x="5" y="10" width="14" height="10" rx="2" />
      <path d="M8 10V8a4 4 0 0 1 8 0v2" />
    </svg>
  );
}
