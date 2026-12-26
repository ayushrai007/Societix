import { PageHeader } from '@/components/PageHeader';
import { DataTable, type Column } from '@/components/DataTable';
import { Badge } from '@/components/Badge';
import { Button } from '@/components/Button';
import { formatDateTime } from '@/lib/format';
import { useNotices } from '@/hooks/useData';
import type { NoticeRow } from '@/data/types';

const columns: Column<NoticeRow>[] = [
  { key: 'title', header: 'Notice', render: (n) => <span style={{ fontWeight: 600 }}>{n.title}</span> },
  { key: 'cat', header: 'Category', render: (n) => <Badge label={n.category} tone="navy" /> },
  { key: 'aud', header: 'Audience', render: (n) => n.audience },
  { key: 'posted', header: 'Posted', render: (n) => formatDateTime(n.postedAt) },
  {
    key: 'pub',
    header: 'Status',
    render: (n) => <Badge label={n.published ? 'Published' : 'Draft'} tone={n.published ? 'emerald' : 'warning'} />,
  },
];

export function NoticesPage() {
  const { data } = useNotices();
  return (
    <>
      <PageHeader
        title="Notices"
        subtitle="Society-wide and tower-specific announcements. Drafts stay hidden until published."
        actions={<Button variant="primary">+ New notice</Button>}
      />
      <DataTable columns={columns} rows={data ?? []} rowKey={(n) => n.id} empty="No notices posted." />
    </>
  );
}
