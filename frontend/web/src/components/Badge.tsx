type Tone = 'emerald' | 'coral' | 'gold' | 'neutral' | 'danger' | 'warning' | 'navy';

const tones: Record<Tone, { bg: string; fg: string }> = {
  emerald: { bg: 'var(--emerald-soft)', fg: 'var(--emerald-deep)' },
  coral: { bg: 'var(--coral-soft)', fg: 'var(--coral)' },
  gold: { bg: 'var(--gold-soft)', fg: '#8a6d2a' },
  neutral: { bg: 'var(--mist-2)', fg: 'var(--muted)' },
  danger: { bg: 'var(--danger-soft)', fg: 'var(--danger)' },
  warning: { bg: 'var(--warning-soft)', fg: 'var(--warning)' },
  navy: { bg: 'var(--mist-2)', fg: 'var(--navy)' },
};

export function Badge({ label, tone = 'neutral' }: { label: string; tone?: Tone }) {
  const t = tones[tone];
  return (
    <span
      style={{
        display: 'inline-flex',
        alignItems: 'center',
        background: t.bg,
        color: t.fg,
        fontSize: 12,
        fontWeight: 600,
        padding: '3px 10px',
        borderRadius: 999,
        whiteSpace: 'nowrap',
      }}
    >
      {label}
    </span>
  );
}
