import { useLocation } from 'react-router-dom';
import { IconSearch, IconBell, IconChevron } from './icons';
import { useAdminUser } from '@/hooks/useData';

const TITLES: Record<string, string> = {
  '/': 'Overview',
  '/residents': 'Residents',
  '/visitors': 'Visitors',
  '/staff': 'Staff management',
  '/accounting': 'Accounting',
  '/complaints': 'Complaints',
  '/notices': 'Notices',
  '/amenities': 'Amenities',
  '/governance': 'Governance & AGM',
  '/privacy': 'Privacy Shield',
  '/settings': 'Settings',
};

export function Topbar() {
  const { pathname } = useLocation();
  const { data: user } = useAdminUser();
  const crumb = TITLES[pathname] ?? 'Workspace';

  return (
    <header
      style={{
        height: 'var(--topbar-h)',
        display: 'flex',
        alignItems: 'center',
        gap: 20,
        padding: '0 28px',
        borderBottom: '1px solid var(--line)',
        background: 'var(--paper)',
        position: 'sticky',
        top: 0,
        zIndex: 10,
      }}
    >
      <div style={{ display: 'flex', alignItems: 'center', gap: 10, fontSize: 14, color: 'var(--muted)' }}>
        <span>Workspace</span>
        <IconChevron size={15} color="var(--muted-2)" />
        <span style={{ fontWeight: 600, color: 'var(--navy)' }}>{crumb}</span>
      </div>

      <div style={{ flex: 1, maxWidth: 520, marginLeft: 'auto' }}>
        <div
          style={{
            display: 'flex',
            alignItems: 'center',
            gap: 10,
            height: 44,
            padding: '0 14px',
            background: 'var(--mist)',
            border: '1px solid var(--line)',
            borderRadius: 12,
            color: 'var(--muted-2)',
          }}
        >
          <IconSearch size={18} color="var(--muted-2)" />
          <input
            placeholder="Search anything…"
            style={{ flex: 1, border: 'none', background: 'transparent', outline: 'none', fontSize: 14, color: 'var(--navy-ink)' }}
          />
          <kbd style={{ fontSize: 11, color: 'var(--muted-2)', background: 'var(--paper)', border: '1px solid var(--line)', borderRadius: 6, padding: '2px 6px' }}>
            ⌘K
          </kbd>
        </div>
      </div>

      <button style={{ position: 'relative', width: 42, height: 42, borderRadius: 11, border: '1px solid var(--line)', background: 'var(--paper)', display: 'grid', placeItems: 'center' }}>
        <IconBell size={20} color="var(--navy-ink)" />
        <span style={{ position: 'absolute', top: 9, right: 10, width: 8, height: 8, borderRadius: 999, background: 'var(--emerald)', border: '2px solid var(--paper)' }} />
      </button>

      <div style={{ display: 'flex', alignItems: 'center', gap: 11 }}>
        <span style={{ width: 40, height: 40, borderRadius: 999, background: 'var(--emerald-soft)', color: 'var(--emerald-deep)', display: 'grid', placeItems: 'center', fontWeight: 700, fontSize: 14 }}>
          {user?.initials ?? 'AS'}
        </span>
        <span>
          <span style={{ display: 'block', fontWeight: 700, fontSize: 14, color: 'var(--navy)' }}>{user?.name ?? 'Admin'}</span>
          <span style={{ display: 'block', fontSize: 12, color: 'var(--muted)' }}>{user?.role ?? 'Admin'}</span>
        </span>
        <IconChevron size={16} color="var(--muted-2)" style={{ transform: 'rotate(90deg)' }} />
      </div>
    </header>
  );
}
