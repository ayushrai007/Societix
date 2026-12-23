# Societix — Resident App (mobile)

The resident-facing app for **Societix**, the privacy-first operating system for housing
societies ("the society that runs itself"). Built with **Expo (React Native + React Native
Web)** so one codebase runs on **iOS, Android, and the web**.

This is the resident surface described in the [frontend architecture](../../docs/archive/06-frontend-architecture.md).
The committee web dashboard (`../web`) and the gate guard app are separate surfaces, not in this app.

## Run it

Use Node.js 26. Run these commands from the Societix repository root.

```bash
cd frontend/mobile
npm ci
npm start            # then press w (web), i (iOS simulator), or a (Android emulator)
```

To add a package, use `npx @expo/agent-cli install <pkg>` to select an SDK-compatible version.

## What's inside

| Area | Screens |
|------|---------|
| Tabs | My Hood, Society, Market Place, Services, Homes (coral active tab) |
| Payments | Dues / Ledger / Advance, Transactions History, My Bills |
| Visitors (Gate) | Pre-approve invite sheet, QR invite pass, Gate Passes, Create Visit Pass |
| Community | Directory, Notice Board, Forum, Amenities |
| Governance | AGM + resolution e-voting (M2) |
| Privacy | Data controls + 30-day purge status (M5) |
| Profile | My Flats, family/help/vehicles/pets, marketplace, settings, support |
| Auth | Account-approval-pending state |

## Architecture

```
app/              Expo Router routes (file = screen, _layout = navigator)
  (tabs)/         bottom tab screens
  (auth)/         approval-pending
  payments/ visitors/ society/ governance/ privacy/ profile/   stack screens
src/
  theme/          design tokens (navy+emerald+coral), typography
  components/      shared primitives (Button, Card, IconTile, QRTicket, …)
  services/        typed API layer — the single mock/real swap point
  data/            fixtures/ (mock data)  +  types/ (domain model)
  hooks/           TanStack Query hooks
  lib/             money (paise), date, query client
```

### Mock data → real backend (one swap point)

Every screen calls typed functions in `src/services/*`, which route through
`src/services/http/client.ts`. Today it returns typed fixtures (`src/data/fixtures`). To point at
the real backend:

```bash
EXPO_PUBLIC_USE_MOCKS=false EXPO_PUBLIC_API_URL=https://your-host/api/v1 npx expo start
```

The service methods already declare the real `/api/v1/*` paths from the OpenAPI spec
(`/invoices`, `/gate/passes`, `/agms`, `/notices`, `/consents`, …), so no screen changes are
needed — the generated OpenAPI client can replace `realRequest` wholesale.

### [Engineering conventions](../../docs/codegen/01-conventions.md)

- Money is **integer paise** (`Paise`), never floats — format with `src/lib/money.ts`.
- Dates are **ISO-8601 strings** (`ISODate`) — format with `src/lib/date.ts`.
- Writes (pay / vote / invite) send a client **`Idempotency-Key`**.
- Errors parse **RFC 9457 `problem+json`**.
- **Privacy (M5):** no ad or analytics SDK is included, by design.

### Icons & illustrations

The colorful "3D" category icons use **native emoji glyphs** rendered in `<Text>` (via
`IconTile` / `ThemedEmoji`) — no image assets, fully offline. Line icons, the QR invite pass, and
empty-state art use `react-native-svg` / `react-native-qrcode-svg`.

## Verify

```bash
npx tsc --noEmit                 # type-checks (fixtures validate against the domain contract)
npx expo export --platform web   # bundles every route with no errors
```
