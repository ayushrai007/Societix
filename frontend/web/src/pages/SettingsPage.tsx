import { PageHeader } from '@/components/PageHeader';
import { Card } from '@/components/Card';
import { Button } from '@/components/Button';
import { IconBuilding } from '@/components/icons';
import { useNavigate } from 'react-router-dom';

export function SettingsPage() {
  const navigate = useNavigate();
  return (
    <>
      <PageHeader eyebrow="Society Workspace" title="Settings" subtitle="Workspace, billing rules, roles and integrations." />
      <Card style={{ padding: 48, textAlign: 'center' }}>
        <div style={{ width: 72, height: 72, borderRadius: 18, background: 'var(--emerald-soft)', display: 'grid', placeItems: 'center', margin: '0 auto 20px' }}>
          <IconBuilding size={34} color="var(--emerald-deep)" />
        </div>
        <h2 style={{ fontSize: 22 }}>Settings workspace</h2>
        <p style={{ color: 'var(--muted)', maxWidth: 440, margin: '12px auto 24px', fontSize: 15, lineHeight: 1.5 }}>
          Billing formulas, roles &amp; permissions, payment-gateway keys and society profile live here. Wire them up once the
          backend endpoints are live.
        </p>
        <Button variant="primary" onClick={() => navigate('/')}>↙ Back to overview</Button>
      </Card>
    </>
  );
}
