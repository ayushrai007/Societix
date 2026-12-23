import type { ReactNode } from 'react';
import { Card } from './Card';

interface Props {
  label: string;
  value: string;
  delta?: string;
  deltaTone?: 'up' | 'down' | 'flat';
  icon?: ReactNode;
  accent?: string; // icon tile bg
}

export function StatCard({ label, value, delta, deltaTone = 'flat', icon, accent = 'var(--emerald-soft)' }: Props) {
  const deltaColor =
    deltaTone === 'up' ? 'var(--emerald-deep)' : deltaTone === 'down' ? 'var(--danger)' : 'var(--muted)';
  return (
    <Card>
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
        <span style={{ fontSize: 13, fontWeight: 600, color: 'var(--muted)' }}>{label}</span>
        {icon ? (
          <span
            style={{
              width: 38,
              height: 38,
              borderRadius: 11,
              background: accent,
              display: 'grid',
              placeItems: 'center',
              color: 'var(--emerald-deep)',
            }}
          >
            {icon}
          </span>
        ) : null}
      </div>
      <div style={{ fontFamily: 'var(--display)', fontSize: 30, fontWeight: 800, color: 'var(--navy)', marginTop: 10, letterSpacing: '-0.02em' }}>
        {value}
      </div>
      {delta ? <div style={{ fontSize: 12.5, fontWeight: 600, color: deltaColor, marginTop: 6 }}>{delta}</div> : null}
    </Card>
  );
}
