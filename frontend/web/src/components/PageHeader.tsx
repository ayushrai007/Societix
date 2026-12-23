import type { ReactNode } from 'react';

interface Props {
  eyebrow?: string;
  title: string;
  subtitle?: string;
  actions?: ReactNode;
}

export function PageHeader({ eyebrow, title, subtitle, actions }: Props) {
  return (
    <div style={{ display: 'flex', alignItems: 'flex-end', justifyContent: 'space-between', gap: 16, marginBottom: 24 }}>
      <div>
        {eyebrow ? (
          <div
            style={{
              display: 'inline-flex',
              alignItems: 'center',
              gap: 7,
              fontSize: 11.5,
              fontWeight: 700,
              letterSpacing: '0.08em',
              textTransform: 'uppercase',
              color: 'var(--emerald-deep)',
              marginBottom: 10,
            }}
          >
            <span style={{ width: 7, height: 7, borderRadius: 999, background: 'var(--emerald)' }} />
            {eyebrow}
          </div>
        ) : null}
        <h1 style={{ fontSize: 30, fontWeight: 800 }}>{title}</h1>
        {subtitle ? <p style={{ margin: '8px 0 0', color: 'var(--muted)', fontSize: 15, maxWidth: 640 }}>{subtitle}</p> : null}
      </div>
      {actions ? <div style={{ display: 'flex', gap: 10, flexShrink: 0 }}>{actions}</div> : null}
    </div>
  );
}
