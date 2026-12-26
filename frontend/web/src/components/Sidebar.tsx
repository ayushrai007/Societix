import { NavLink } from 'react-router-dom';
import type { ReactNode } from 'react';
import {
  IconGrid,
  IconResidents,
  IconVisitor,
  IconShield,
  IconWallet,
  IconChat,
  IconClipboard,
  IconBuilding,
  IconSettings,
  IconVote,
  IconLock,
  IconChevron,
} from './icons';
import { useWorkspace } from '@/hooks/useData';

interface Item {
  to: string;
  label: string;
  icon: (p: { size?: number; color?: string }) => ReactNode;
  badge?: number;
}

const MAIN: Item[] = [
  { to: '/', label: 'Overview', icon: IconGrid },
  { to: '/residents', label: 'Residents', icon: IconResidents },
  { to: '/visitors', label: 'Visitors', icon: IconVisitor },
  { to: '/staff', label: 'Staff management', icon: IconShield },
  { to: '/accounting', label: 'Accounting', icon: IconWallet },
  { to: '/complaints', label: 'Complaints', icon: IconChat, badge: 12 },
  { to: '/notices', label: 'Notices', icon: IconClipboard },
  { to: '/amenities', label: 'Amenities', icon: IconBuilding },
];

const GOVERNANCE: Item[] = [
  { to: '/governance', label: 'Governance & AGM', icon: IconVote },
  { to: '/privacy', label: 'Privacy Shield', icon: IconLock },
];

export function Sidebar() {
  const { data: ws } = useWorkspace();

  return (
    <aside
      style={{
        width: 'var(--sidebar-w)',
        flexShrink: 0,
        background: 'var(--paper)',
        borderRight: '1px solid var(--line)',
        height: '100vh',
        position: 'sticky',
        top: 0,
        display: 'flex',
        flexDirection: 'column',
        overflowY: 'auto',
      }}
    >
      {/* Brand */}
      <div style={{ padding: '22px 20px 14px', display: 'flex', alignItems: 'center', gap: 11 }}>
        <div
          style={{
            width: 40,
            height: 40,
            borderRadius: 11,
            background: 'linear-gradient(145deg,var(--navy) 0%, var(--navy-deep) 55%, var(--emerald-deep) 140%)',
            display: 'grid',
            placeItems: 'center',
            color: '#fff',
            fontFamily: 'var(--display)',
            fontWeight: 800,
            fontSize: 20,
          }}
        >
          S
        </div>
        <div>
          <div style={{ fontFamily: 'var(--display)', fontWeight: 800, fontSize: 20, color: 'var(--navy)', letterSpacing: '-0.03em' }}>
            Societix
          </div>
          <div style={{ fontSize: 11, color: 'var(--muted)' }}>The society that runs itself.</div>
        </div>
      </div>

      {/* Workspace switcher */}
      <div style={{ padding: '6px 14px 14px' }}>
        <button
          style={{
            width: '100%',
            display: 'flex',
            alignItems: 'center',
            gap: 11,
            padding: '12px 14px',
            background: 'var(--paper)',
            border: '1px solid var(--line)',
            borderRadius: 14,
            boxShadow: 'var(--shadow-sm)',
            textAlign: 'left',
          }}
        >
          <span style={{ width: 38, height: 38, borderRadius: 10, background: 'var(--emerald-soft)', display: 'grid', placeItems: 'center' }}>
            <IconBuilding size={20} color="var(--emerald-deep)" />
          </span>
          <span style={{ flex: 1, minWidth: 0 }}>
            <span style={{ display: 'block', fontWeight: 700, fontSize: 14.5, color: 'var(--navy)', whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' }}>
              {ws?.name ?? 'Society'}
            </span>
            <span style={{ display: 'block', fontSize: 12, color: 'var(--muted)' }}>{ws?.kind ?? 'Workspace'}</span>
          </span>
          <IconChevron size={16} color="var(--muted-2)" style={{ transform: 'rotate(90deg)' }} />
        </button>
      </div>

      <Group title="Main Menu" items={MAIN} />
      <Group title="Governance" items={GOVERNANCE} />

      <div style={{ marginTop: 'auto' }}>
        <Group title="Other" items={[{ to: '/settings', label: 'Settings', icon: IconSettings }]} />
      </div>
    </aside>
  );
}

function Group({ title, items }: { title: string; items: Item[] }) {
  return (
    <nav style={{ padding: '10px 14px' }}>
      <div style={{ fontSize: 11, fontWeight: 700, letterSpacing: '0.08em', textTransform: 'uppercase', color: 'var(--muted-2)', padding: '8px 10px' }}>
        {title}
      </div>
      {items.map((it) => (
        <NavLink key={it.to} to={it.to} end={it.to === '/'} style={{ display: 'block' }}>
          {({ isActive }) => (
            <span
              style={{
                display: 'flex',
                alignItems: 'center',
                gap: 12,
                padding: '11px 12px',
                borderRadius: 12,
                marginBottom: 2,
                fontSize: 14.5,
                fontWeight: isActive ? 700 : 500,
                color: isActive ? 'var(--emerald-deep)' : 'var(--navy-ink)',
                background: isActive ? 'var(--emerald-soft)' : 'transparent',
              }}
            >
              <it.icon size={20} color={isActive ? 'var(--emerald-deep)' : 'var(--muted)'} />
              <span style={{ flex: 1 }}>{it.label}</span>
              {it.badge ? (
                <span style={{ background: 'var(--mist-2)', color: 'var(--muted)', fontSize: 12, fontWeight: 700, padding: '1px 8px', borderRadius: 999 }}>
                  {it.badge}
                </span>
              ) : null}
            </span>
          )}
        </NavLink>
      ))}
    </nav>
  );
}
