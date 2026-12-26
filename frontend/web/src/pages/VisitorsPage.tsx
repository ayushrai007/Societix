import { PageHeader } from '@/components/PageHeader';
import { DataTable, type Column } from '@/components/DataTable';
import { Badge } from '@/components/Badge';
import { formatDateTime } from '@/lib/format';
import { useVisitors } from '@/hooks/useData';
import type { VisitorRow } from '@/data/types';

const tone = { in: 'emerald', out: 'neutral', expected: 'warning', denied: 'danger' } as const;
const label = { in: 'Inside', out: 'Left', expected: 'Expected', denied: 'Denied' } as const;

const columns: Column<VisitorRow>[] = [
  { key: 'name', header: 'Visitor', render: (v) => <span style={{ fontWeight: 600 }}>{v.name}</span> },
  { key: 'purpose', header: 'Purpose', render: (v) => v.purpose },
  { key: 'flat', header: 'Flat', render: (v) => v.flat },
  { key: 'in', header: 'Check-in', render: (v) => formatDateTime(v.checkIn) },
  { key: 'out', header: 'Check-out', render: (v) => (v.checkOut ? formatDateTime(v.checkOut) : '—') },
  { key: 'status', header: 'Status', render: (v) => <Badge label={label[v.status]} tone={tone[v.status]} /> },
];

export function VisitorsPage() {
  const { data } = useVisitors();
  return (
    <>
      <PageHeader title="Visitors" subtitle="Live gate activity. Visitor photos & numbers auto-delete after 30 days (Privacy Shield)." />
      <DataTable columns={columns} rows={data ?? []} rowKey={(v) => v.id} empty="No visitors logged today." />
    </>
  );
}
