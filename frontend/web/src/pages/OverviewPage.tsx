import { PageHeader } from '@/components/PageHeader';
import { StatCard } from '@/components/StatCard';
import { Card } from '@/components/Card';
import { Badge } from '@/components/Badge';
import { Button } from '@/components/Button';
import { IconWallet, IconChat, IconVisitor, IconResidents } from '@/components/icons';
import { formatPaise } from '@/lib/format';
import { useOverviewStats, usePendingActions, useCollection, useWorkspace } from '@/hooks/useData';

export function OverviewPage() {
  const { data: ws } = useWorkspace();
  const { data: stats } = useOverviewStats();
  const { data: pending } = usePendingActions();
  const { data: collection } = useCollection();

  return (
    <>
      <PageHeader
        eyebrow="Society Workspace"
        title="Overview"
        subtitle={`A live snapshot of ${ws?.name ?? 'your society'} — collections, visitors, complaints and approvals.`}
        actions={<Button variant="primary">+ Add payment</Button>}
      />

      {/* Stat row */}
      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit,minmax(220px,1fr))', gap: 16 }}>
        <StatCard
          label="Collection rate"
          value={`${stats?.collectionRatePct ?? 0}%`}
          delta="▲ 4% vs last month"
          deltaTone="up"
          icon={<IconWallet size={20} />}
        />
        <StatCard
          label="Outstanding dues"
          value={stats ? formatPaise(stats.outstandingMinor, { short: true }) : '—'}
          delta={`${stats?.defaulters ?? 0} defaulters`}
          deltaTone="down"
          icon={<IconResidents size={20} />}
          accent="var(--coral-soft)"
        />
        <StatCard
          label="Open complaints"
          value={String(stats?.openComplaints ?? 0)}
          delta="2 in progress"
          icon={<IconChat size={20} />}
          accent="var(--warning-soft)"
        />
        <StatCard
          label="Visitors today"
          value={String(stats?.visitorsToday ?? 0)}
          delta="live at the gate"
          deltaTone="up"
          icon={<IconVisitor size={20} />}
        />
      </div>

      <div style={{ display: 'grid', gridTemplateColumns: '1.6fr 1fr', gap: 16, marginTop: 16, alignItems: 'start' }}>
        {/* Collection chart */}
        <Card>
          <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 18 }}>
            <h3 style={{ fontSize: 17 }}>Collections — last 6 months</h3>
            <Badge label="Collected vs billed" tone="emerald" />
          </div>
          <CollectionChart data={collection ?? []} />
        </Card>

        {/* Pending actions */}
        <Card>
          <h3 style={{ fontSize: 17, marginBottom: 16 }}>Pending actions</h3>
          <PendingRow label="Move-in requests" sub="New resident approvals" value={pending?.moveIn ?? 0} tone="emerald" />
          <PendingRow label="Staff registration" sub="Awaiting verification" value={pending?.staff ?? 0} tone="navy" />
          <PendingRow label="Service requests" sub="Daily help & vendors" value={pending?.services ?? 0} tone="gold" />
          <PendingRow label="Complaints in progress" sub="Being worked on" value={pending?.complaintsInProgress ?? 0} tone="warning" />
          <PendingRow label="Already-paid requests" sub="Bills marked paid offline" value={pending?.alreadyPaidRequests ?? 0} tone="coral" last />
        </Card>
      </div>

      {/* Quick links */}
      <Card style={{ marginTop: 16 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 16 }}>
          <h3 style={{ fontSize: 17 }}>Quick links</h3>
          <Badge label="6 saved" tone="emerald" />
        </div>
        <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit,minmax(200px,1fr))', gap: 12 }}>
          {['Account settings', 'Add payment', 'Approve vouchers', 'Balance sheet', 'Current outstanding', 'Open tickets'].map((q) => (
            <div
              key={q}
              style={{
                display: 'flex',
                alignItems: 'center',
                gap: 12,
                padding: '14px 16px',
                border: '1px solid var(--line)',
                borderRadius: 14,
                fontWeight: 600,
                fontSize: 14,
                color: 'var(--navy-ink)',
              }}
            >
              <span style={{ width: 30, height: 30, borderRadius: 999, background: 'var(--emerald-soft)', display: 'grid', placeItems: 'center' }}>
                <IconWallet size={16} color="var(--emerald-deep)" />
              </span>
              {q}
            </div>
          ))}
        </div>
      </Card>
    </>
  );
}

function PendingRow({
  label,
  sub,
  value,
  tone,
  last,
}: {
  label: string;
  sub: string;
  value: number;
  tone: 'emerald' | 'navy' | 'gold' | 'warning' | 'coral';
  last?: boolean;
}) {
  return (
    <div
      style={{
        display: 'flex',
        alignItems: 'center',
        justifyContent: 'space-between',
        padding: '12px 0',
        borderBottom: last ? 'none' : '1px solid var(--line)',
      }}
    >
      <div>
        <div style={{ fontWeight: 600, fontSize: 14.5, color: 'var(--navy-ink)' }}>{label}</div>
        <div style={{ fontSize: 12.5, color: 'var(--muted)' }}>{sub}</div>
      </div>
      <Badge label={String(value)} tone={tone} />
    </div>
  );
}

function CollectionChart({ data }: { data: { month: string; collectedMinor: number; billedMinor: number }[] }) {
  const max = Math.max(1, ...data.map((d) => d.billedMinor));
  return (
    <div style={{ display: 'flex', alignItems: 'flex-end', gap: 16, height: 180, paddingTop: 10 }}>
      {data.map((d) => {
        const billedH = (d.billedMinor / max) * 150;
        const collectedH = (d.collectedMinor / max) * 150;
        return (
          <div key={d.month} style={{ flex: 1, display: 'flex', flexDirection: 'column', alignItems: 'center', gap: 8 }}>
            <div style={{ position: 'relative', width: 34, height: 150, display: 'flex', alignItems: 'flex-end', justifyContent: 'center' }}>
              <div style={{ position: 'absolute', bottom: 0, width: 34, height: billedH, background: 'var(--mist-2)', borderRadius: 8 }} />
              <div style={{ position: 'absolute', bottom: 0, width: 34, height: collectedH, background: 'linear-gradient(180deg,var(--emerald),var(--emerald-deep))', borderRadius: 8 }} />
            </div>
            <span style={{ fontSize: 12, color: 'var(--muted)', fontWeight: 600 }}>{d.month}</span>
          </div>
        );
      })}
    </div>
  );
}
