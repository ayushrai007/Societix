import { PageHeader } from '@/components/PageHeader';
import { DataTable, type Column } from '@/components/DataTable';
import { Badge } from '@/components/Badge';
import { Button } from '@/components/Button';
import { useStaff } from '@/hooks/useData';
import type { StaffMember } from '@/data/types';

const columns: Column<StaffMember>[] = [
  {
    key: 'name',
    header: 'Staff',
    render: (s) => (
      <div style={{ display: 'flex', alignItems: 'center', gap: 10 }}>
        <span style={{ width: 34, height: 34, borderRadius: 999, background: 'var(--mist-2)', color: 'var(--navy)', display: 'grid', placeItems: 'center', fontWeight: 700, fontSize: 13 }}>
          {s.name.slice(0, 2).toUpperCase()}
        </span>
        <span style={{ fontWeight: 600 }}>{s.name}</span>
      </div>
    ),
  },
  { key: 'role', header: 'Role', render: (s) => s.role },
  { key: 'shift', header: 'Shift', render: (s) => s.shift },
  { key: 'phone', header: 'Phone', render: (s) => s.phone },
  {
    key: 'status',
    header: 'Status',
    render: (s) => <Badge label={s.status === 'on_duty' ? 'On duty' : 'Off duty'} tone={s.status === 'on_duty' ? 'emerald' : 'neutral'} />,
  },
];

export function StaffPage() {
  const { data } = useStaff();
  return (
    <>
      <PageHeader
        eyebrow="Society Workspace"
        title="Staff management"
        subtitle="Guards, housekeeping and maintenance staff — shifts, verification and duty status."
        actions={<Button variant="primary">+ Add staff</Button>}
      />
      <DataTable columns={columns} rows={data ?? []} rowKey={(s) => s.id} empty="No staff registered." />
    </>
  );
}
