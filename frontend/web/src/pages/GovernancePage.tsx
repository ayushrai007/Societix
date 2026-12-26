import { PageHeader } from '@/components/PageHeader';
import { Card } from '@/components/Card';
import { Badge } from '@/components/Badge';
import { Button } from '@/components/Button';

export function GovernancePage() {
  return (
    <>
      <PageHeader
        eyebrow="Module M2"
        title="Governance & AGM"
        subtitle="Run the AGM: send legal notices, track quorum live, and open resolutions for secret, verifiable e-voting."
        actions={<Button variant="primary">+ Schedule AGM</Button>}
      />
      <Card>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
          <h3 style={{ fontSize: 18 }}>Annual General Meeting 2026</h3>
          <Badge label="Quorum 42%" tone="gold" />
        </div>
        <div style={{ fontSize: 14, color: 'var(--muted)', marginTop: 6 }}>Scheduled · 05 Jan 2027, 6:00 PM · Clubhouse</div>
        <div style={{ height: 10, borderRadius: 999, background: 'var(--mist-2)', marginTop: 16, overflow: 'hidden' }}>
          <div style={{ width: '42%', height: 10, background: 'linear-gradient(90deg,var(--emerald),var(--emerald-deep))' }} />
        </div>
        <div style={{ fontSize: 13, color: 'var(--muted)', marginTop: 8 }}>3 resolutions open for e-voting · 311 of 742 residents attending</div>

        <div style={{ marginTop: 20, display: 'grid', gap: 12 }}>
          {[
            { t: 'New gym equipment budget (₹4.5L)', s: 'For 88 · Against 12 · Abstain 5' },
            { t: 'Solar rooftop installation proposal', s: 'Voting open' },
            { t: 'Revise visitor entry timings', s: 'Voting open' },
          ].map((r) => (
            <div key={r.t} style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', padding: '14px 16px', border: '1px solid var(--line)', borderRadius: 14 }}>
              <div>
                <div style={{ fontWeight: 600 }}>{r.t}</div>
                <div style={{ fontSize: 12.5, color: 'var(--muted)', marginTop: 2 }}>{r.s}</div>
              </div>
              <Button variant="ghost" style={{ height: 34, fontSize: 13 }}>View tally</Button>
            </div>
          ))}
        </div>
      </Card>
    </>
  );
}
