import { PageHeader } from '@/components/PageHeader';
import { DataTable, type Column } from '@/components/DataTable';
import { Badge } from '@/components/Badge';
import { Button } from '@/components/Button';
import { formatPaise } from '@/lib/format';
import { useResidents } from '@/hooks/useData';
import type { ResidentRow } from '@/data/types';

const statusTone = { active: 'emerald', pending: 'warning', inactive: 'neutral' } as const;

const columns: Column<ResidentRow>[] = [
  {
    key: 'name',
    header: 'Resident',
    render: (r) => (
      <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
        <span style={{ width: 34, height: 34, borderRadius: 999, background: 'var(--emerald-soft)', color: 'var(--emerald-deep)', display: 'grid', placeItems: 'center', fontWeight: 700, fontSize: 13 }}>
          {r.name.slice(0, 2).toUpperCase()}
        </span>
        <div>
          <div style={{ fontWeight: 600 }}>{r.name}</div>
          <div style={{ fontSize: 12.5, color: 'var(--muted)', textTransform: 'capitalize' }}>{r.relation}</div>
        </div>
      </div>
    ),
  },
  { key: 'flat', header: 'Flat', render: (r) => r.flat },
  { key: 'block', header: 'Block', render: (r) => r.block },
  { key: 'phone', header: 'Phone', render: (r) => r.phone },
  {
    key: 'dues',
    header: 'Dues',
    align: 'right',
    render: (r) =>
      r.duesMinor > 0 ? <span style={{ color: 'var(--danger)', fontWeight: 600 }}>{formatPaise(r.duesMinor)}</span> : <span style={{ color: 'var(--muted-2)' }}>—</span>,
  },
  {
    key: 'status',
    header: 'Status',
    render: (r) => <Badge label={r.status} tone={statusTone[r.status]} />,
  },
];

export function ResidentsPage() {
  const { data } = useResidents();
  return (
    <>
      <PageHeader
        title="Residents"
        subtitle="Owners and tenants across all towers. Approve move-ins and track dues."
        actions={<Button variant="primary">+ Add resident</Button>}
      />
      <DataTable columns={columns} rows={data ?? []} rowKey={(r) => r.id} empty="No residents yet." />
    </>
  );
}
