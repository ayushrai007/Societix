# Societix — Committee Web Dashboard (web)

The committee/admin console for **Societix**, built with React 19, TypeScript, and Vite. See
the [frontend architecture](../../docs/archive/06-frontend-architecture.md) §2.
Navy + emerald brand, same design tokens as the resident `../mobile` app.

## Run it

Use Node.js 26. Run these commands from the Societix repository root.

```bash
cd frontend/web
npm ci
npm run dev        # Vite dev server (http://localhost:5173)
npm run build      # type-check + production build to dist/
npm run preview    # serve the built app
```

## Pages (sidebar nav, matching the reference dashboard)

| Route | Page |
|-------|------|
| `/` | Overview — stat cards, collections chart, pending actions, quick links |
| `/residents` | Residents table (owners/tenants, dues, status) |
| `/visitors` | Live gate activity |
| `/staff` | Staff management (guards, housekeeping, shifts) |
| `/accounting` | Invoices · Payouts (maker-checker approve) · Ledger accounts |
| `/complaints` | Resident tickets, priority + status |
| `/notices` | Announcements (published/draft) |
| `/amenities` | Facility cards with live status |
| `/governance` | AGM + resolutions + e-voting tally (M2) |
| `/privacy` | Privacy Shield — purge status, DSRs, masking (M5) |
| `/settings` | Workspace settings (placeholder) |

## Architecture

```
src/
  AppLayout.tsx        sidebar + topbar shell (React Router <Outlet/>)
  App.tsx              route table
  components/          Sidebar, Topbar, Card, StatCard, Badge, Button,
                       PageHeader, DataTable, icons (inline SVG)
  pages/               one file per route
  services/            client.ts (mock/real swap) + api.ts (typed reads)
  data/                fixtures.ts + types.ts
  hooks/useData.ts     TanStack Query hooks
  lib/                 format (paise/date), query client
  index.css            design tokens (navy+emerald) + base styles
```

### Mock data → real backend (one swap point)

Pages read through TanStack Query hooks → `src/services/api.ts` → `src/services/client.ts`.
Today it returns typed fixtures. To hit the real backend:

```bash
VITE_USE_MOCKS=false VITE_API_URL=https://your-host/api/v1 npm run dev
```

Service methods already declare the real `/api/v1/*` paths (`/invoices`, `/payouts`,
`/ledger/accounts`, `/gate/visits`, `/notices`, `/amenities`, …), so the generated OpenAPI client
drops in without touching pages. Money is integer **paise**, dates are **ISO strings**, and payout
approval sends an **Idempotency-Key** (maker-checker).

## Verify

```bash
npx tsc -b        # type-checks clean
npm run build     # 95 modules, no errors
```
