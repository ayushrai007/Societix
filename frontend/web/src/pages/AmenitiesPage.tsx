import { PageHeader } from '@/components/PageHeader';
import { Card } from '@/components/Card';
import { Badge } from '@/components/Badge';
import { Button } from '@/components/Button';
import { useAmenities } from '@/hooks/useData';

const statusTone = { open: 'emerald', closed: 'neutral', maintenance: 'warning' } as const;
const statusLabel = { open: 'Open', closed: 'Closed', maintenance: 'Maintenance' } as const;

export function AmenitiesPage() {
  const { data } = useAmenities();
  return (
    <>
      <PageHeader
        title="Amenities"
        subtitle="Bookable facilities and their live status. Configure hours, capacity and classes."
        actions={<Button variant="primary">+ Add amenity</Button>}
      />
      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit,minmax(260px,1fr))', gap: 16 }}>
        {(data ?? []).map((a) => (
          <Card key={a.id}>
            <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
              <span style={{ fontSize: 34 }}>{a.emoji}</span>
              <Badge label={statusLabel[a.status]} tone={statusTone[a.status]} />
            </div>
            <h3 style={{ fontSize: 17, marginTop: 14 }}>{a.name}</h3>
            <div style={{ fontSize: 13.5, color: 'var(--muted)', marginTop: 4 }}>{a.location}</div>
            <div style={{ display: 'flex', gap: 20, marginTop: 16, paddingTop: 14, borderTop: '1px solid var(--line)' }}>
              <Meta label="Open hours" value={a.openHours} />
              <Meta label="Capacity" value={String(a.maxUsers)} />
              <Meta label="Today" value={`${a.bookingsToday} booked`} />
            </div>
          </Card>
        ))}
      </div>
    </>
  );
}

function Meta({ label, value }: { label: string; value: string }) {
  return (
    <div>
      <div style={{ fontSize: 11.5, color: 'var(--muted-2)', textTransform: 'uppercase', letterSpacing: '0.05em', fontWeight: 700 }}>{label}</div>
      <div style={{ fontSize: 13.5, color: 'var(--navy-ink)', fontWeight: 600, marginTop: 3 }}>{value}</div>
    </div>
  );
}
