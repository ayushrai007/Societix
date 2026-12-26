import { PageHeader } from '@/components/PageHeader';
import { DataTable, type Column } from '@/components/DataTable';
import { Badge } from '@/components/Badge';
import { formatDateTime } from '@/lib/format';
import { useComplaints } from '@/hooks/useData';
import type { Complaint } from '@/data/types';

const statusTone = { open: 'coral', in_progress: 'warning', resolved: 'emerald', closed: 'neutral' } as const;
const statusLabel = { open: 'Open', in_progress: 'In progress', resolved: 'Resolved', closed: 'Closed' } as const;
const prioTone = { high: 'danger', medium: 'warning', low: 'neutral' } as const;

const columns: Column<Complaint>[] = [
  { key: 'ticket', header: 'Ticket', render: (c) => <span style={{ fontFamily: 'var(--display)', color: 'var(--muted)' }}>{c.ticket}</span> },
  { key: 'title', header: 'Issue', render: (c) => <span style={{ fontWeight: 600 }}>{c.title}</span> },
  { key: 'flat', header: 'Flat', render: (c) => c.flat },
  { key: 'cat', header: 'Category', render: (c) => c.category },
  { key: 'prio', header: 'Priority', render: (c) => <Badge label={c.priority} tone={prioTone[c.priority]} /> },
  { key: 'created', header: 'Raised', render: (c) => formatDateTime(c.createdAt) },
  { key: 'status', header: 'Status', render: (c) => <Badge label={statusLabel[c.status]} tone={statusTone[c.status]} /> },
];

export function ComplaintsPage() {
  const { data } = useComplaints();
  return (
    <>
      <PageHeader title="Complaints" subtitle="Resident tickets across the society — triage by priority and track to resolution." />
      <DataTable columns={columns} rows={data ?? []} rowKey={(c) => c.id} empty="No complaints — all clear." />
    </>
  );
}
