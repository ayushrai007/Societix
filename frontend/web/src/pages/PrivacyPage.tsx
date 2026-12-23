import { PageHeader } from '@/components/PageHeader';
import { Card } from '@/components/Card';
import { Badge } from '@/components/Badge';
import { IconLock } from '@/components/icons';

export function PrivacyPage() {
  return (
    <>
      <PageHeader
        eyebrow="Module M5"
        title="Privacy Shield"
        subtitle="Societix' brand promise and legal shield (DPDP Act): no ads, no trackers, and visitor data auto-deleted after 30 days."
      />

      <Card style={{ display: 'flex', gap: 16, alignItems: 'center', background: 'var(--emerald-soft)', border: '1px solid var(--emerald-soft)' }}>
        <span style={{ width: 48, height: 48, borderRadius: 14, background: 'var(--paper)', display: 'grid', placeItems: 'center' }}>
          <IconLock size={24} color="var(--emerald-deep)" />
        </span>
        <div>
          <div style={{ fontWeight: 700, fontSize: 16, color: 'var(--emerald-deep)' }}>No ads. No trackers. Ever.</div>
          <div style={{ fontSize: 13.5, color: 'var(--navy-ink)', marginTop: 2 }}>
            Automated dependency checks block any ad/analytics SDK from shipping.
          </div>
        </div>
        <Badge label="Compliant" tone="emerald" />
      </Card>

      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit,minmax(240px,1fr))', gap: 16, marginTop: 16 }}>
        <Card>
          <h3 style={{ fontSize: 16 }}>Visitor data purge</h3>
          <Metric label="Retention period" value="30 days" />
          <Metric label="Next auto-purge" value="22 Jan 2027" />
          <Metric label="Records pending purge" value="1,284" />
        </Card>
        <Card>
          <h3 style={{ fontSize: 16 }}>Data subject requests</h3>
          <Metric label="Open requests" value="2" />
          <Metric label="Avg. resolution" value="1.4 days" />
          <Metric label="Overdue" value="0" />
        </Card>
        <Card>
          <h3 style={{ fontSize: 16 }}>Directory masking</h3>
          <Metric label="Numbers hidden" value="131 residents" />
          <Metric label="Default visibility" value="Masked" />
          <Metric label="Consent coverage" value="100%" />
        </Card>
      </div>
    </>
  );
}

function Metric({ label, value }: { label: string; value: string }) {
  return (
    <div style={{ display: 'flex', justifyContent: 'space-between', padding: '9px 0', borderBottom: '1px solid var(--line)' }}>
      <span style={{ fontSize: 13.5, color: 'var(--muted)' }}>{label}</span>
      <span style={{ fontSize: 13.5, fontWeight: 600, color: 'var(--navy-ink)' }}>{value}</span>
    </div>
  );
}
