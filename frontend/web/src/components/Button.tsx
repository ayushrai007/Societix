import type { CSSProperties, ReactNode } from 'react';

type Variant = 'primary' | 'ghost' | 'dark' | 'coral';

const variants: Record<Variant, CSSProperties> = {
  primary: { background: 'var(--emerald)', color: '#fff', border: '1px solid var(--emerald)' },
  dark: { background: 'var(--navy)', color: '#fff', border: '1px solid var(--navy)' },
  coral: { background: 'var(--coral)', color: '#fff', border: '1px solid var(--coral)' },
  ghost: { background: 'var(--paper)', color: 'var(--navy)', border: '1px solid var(--line-strong)' },
};

export function Button({
  children,
  onClick,
  variant = 'primary',
  disabled,
  style,
}: {
  children: ReactNode;
  onClick?: () => void;
  variant?: Variant;
  disabled?: boolean;
  style?: CSSProperties;
}) {
  return (
    <button
      onClick={onClick}
      disabled={disabled}
      style={{
        display: 'inline-flex',
        alignItems: 'center',
        gap: 8,
        height: 42,
        padding: '0 18px',
        borderRadius: 12,
        fontSize: 14,
        fontWeight: 600,
        opacity: disabled ? 0.5 : 1,
        transition: 'transform .1s ease, filter .1s ease',
        ...variants[variant],
        ...style,
      }}
      onMouseDown={(e) => (e.currentTarget.style.transform = 'translateY(1px)')}
      onMouseUp={(e) => (e.currentTarget.style.transform = 'translateY(0)')}
    >
      {children}
    </button>
  );
}
