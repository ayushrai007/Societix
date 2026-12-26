import { useState } from 'react';
import { PageHeader } from '@/components/PageHeader';
import { DataTable, type Column } from '@/components/DataTable';
import { Badge } from '@/components/Badge';
import { Button } from '@/components/Button';
import { StatCard } from '@/components/StatCard';
import { IconWallet } from '@/components/icons';
import { formatPaise, formatDate } from '@/lib/format';
import { useInvoices, usePayouts, useLedgerAccounts, useApprovePayout, useOverviewStats } from '@/hooks/useData';
import type { InvoiceRow, PayoutRow, LedgerAccountRow } from '@/data/types';

type Tab = 'invoices' | 'payouts' | 'ledger';

const invTone = { paid: 'emerald', due: 'warning', overdue: 'danger', partially_paid: 'gold' } as const;
const invLabel = { paid: 'Paid', due: 'Due', overdue: 'Overdue', partially_paid: 'Partial' } as const;

export function AccountingPage() {
  const [tab, setTab] = useState<Tab>('invoices');
  const { data: stats } = useOverviewStats();

  return (
    <>
      <PageHeader
        title="Accounting"
        subtitle="Double-entry treasury — invoices, vendor payouts (maker-checker) and the ledger."
        actions={<Button variant="primary">+ Raise invoice</Button>}
      />

      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit,minmax(220px,1fr))', gap: 16, marginBottom: 20 }}>
        <StatCard label="Collected this month" value={stats ? formatPaise(stats.monthlyCollectedMinor, { short: true }) : '—'} icon={<IconWallet size={20} />} deltaTone="up" delta="▲ on track" />
        <StatCard label="Billed this month" value={stats ? formatPaise(stats.monthlyBilledMinor, { short: true }) : '—'} icon={<IconWallet size={20} />} accent="var(--mist-2)" />
        <StatCard label="Outstanding" value={stats ? formatPaise(stats.outstandingMinor, { short: true }) : '—'} icon={<IconWallet size={20} />} accent="var(--coral-soft)" deltaTone="down" delta={`${stats?.defaulters ?? 0} defaulters`} />
      </div>

      <div style={{ display: 'flex', gap: 6, marginBottom: 16, background: 'var(--mist-2)', padding: 4, borderRadius: 999, width: 'fit-content' }}>
        {(['invoices', 'payouts', 'ledger'] as Tab[]).map((t) => (
          <button
            key={t}
            onClick={() => setTab(t)}
            style={{
              padding: '9px 18px',
              borderRadius: 999,
              border: 'none',
              fontSize: 14,
              fontWeight: 600,
              textTransform: 'capitalize',
              background: tab === t ? 'var(--paper)' : 'transparent',
              color: tab === t ? 'var(--navy)' : 'var(--muted)',
              boxShadow: tab === t ? 'var(--shadow-sm)' : 'none',
            }}
          >
            {t === 'ledger' ? 'Ledger accounts' : t}
          </button>
        ))}
      </div>

      {tab === 'invoices' && <InvoicesTable />}
      {tab === 'payouts' && <PayoutsTable />}
      {tab === 'ledger' && <LedgerTable />}
    </>
  );
}

function InvoicesTable() {
  const { data } = useInvoices();
  const columns: Column<InvoiceRow>[] = [
    { key: 'flat', header: 'Flat', render: (r) => <span style={{ fontWeight: 600 }}>{r.flat}</span> },
    { key: 'title', header: 'Invoice', render: (r) => r.title },
    { key: 'amount', header: 'Amount', align: 'right', render: (r) => formatPaise(r.amountMinor) },
    { key: 'due', header: 'Due date', render: (r) => formatDate(r.dueDate) },
    { key: 'status', header: 'Status', render: (r) => <Badge label={invLabel[r.status]} tone={invTone[r.status]} /> },
  ];
  return <DataTable columns={columns} rows={data ?? []} rowKey={(r) => r.id} />;
}

function PayoutsTable() {
  const { data } = usePayouts();
  const approve = useApprovePayout();
  const columns: Column<PayoutRow>[] = [
    { key: 'vendor', header: 'Vendor', render: (r) => <span style={{ fontWeight: 600 }}>{r.vendor}</span> },
    { key: 'cat', header: 'Category', render: (r) => r.category },
    { key: 'amount', header: 'Amount', align: 'right', render: (r) => formatPaise(r.amountMinor) },
    { key: 'by', header: 'Requested by', render: (r) => r.requestedBy },
    { key: 'date', header: 'Date', render: (r) => formatDate(r.date) },
    {
      key: 'status',
      header: 'Approval',
      render: (r) =>
        r.status === 'pending' ? (
          <Button variant="primary" style={{ height: 32, padding: '0 14px', fontSize: 13 }} onClick={() => approve.mutate(r.id)} disabled={approve.isPending}>
            Approve
          </Button>
        ) : (
          <Badge label={r.status === 'approved' ? 'Approved' : 'Rejected'} tone={r.status === 'approved' ? 'emerald' : 'danger'} />
        ),
    },
  ];
  return <DataTable columns={columns} rows={data ?? []} rowKey={(r) => r.id} />;
}

function LedgerTable() {
  const { data } = useLedgerAccounts();
  const columns: Column<LedgerAccountRow>[] = [
    { key: 'code', header: 'Code', render: (r) => <span style={{ fontFamily: 'var(--display)', color: 'var(--muted)' }}>{r.code}</span> },
    { key: 'name', header: 'Account', render: (r) => <span style={{ fontWeight: 600 }}>{r.name}</span> },
    { key: 'type', header: 'Type', render: (r) => <Badge label={r.type} tone="navy" /> },
    { key: 'bal', header: 'Balance', align: 'right', render: (r) => formatPaise(r.balanceMinor, { short: true }) },
  ];
  return <DataTable columns={columns} rows={data ?? []} rowKey={(r) => r.id} />;
}
