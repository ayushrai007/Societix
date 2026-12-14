# Non-functional requirements

**Status:** Active. This page is the single source for Societix's accessibility, localisation,
bandwidth, performance, availability and recovery targets (PLT-19, PLT-20). Other documents link
here instead of stating their own numbers.

Every number is a **hypothesis** until it has been measured. A target moves to `MEASURED` only when
the "how measured" check has run and its result is recorded here with a date. Sales and pilot
material may promise only `MEASURED` targets.

## 1. Accessibility

Target: **WCAG 2.2 level AA** for every resident flow and every guard flow. Committee web screens
follow the same rules.

Each flow must work with:

- **Keyboard only.** Every action can be reached and used with the keyboard. Focus order follows
  the visual order. Focus is never trapped.
- **Visible focus.** The focused element is always visible. After a dialog closes, focus returns
  to the control that opened it.
- **Labels.** Every input, icon button and image has a text label that a screen reader reads.
  Errors name the field and say how to fix it.
- **Status announcements.** Results that appear without a page change (a visitor approved, a
  payment confirmed, a sync finished) are announced to screen readers through a live region.
- **200% zoom.** Text can be zoomed to 200% without loss of content or function, and without
  sideways scrolling on a phone.
- **Not colour alone.** State (approved, denied, overdue) is shown by text or an icon as well as
  by colour. Text contrast is at least 4.5:1.
- **Touch targets.** Guard-app buttons are large enough for quick use with gloves or in a hurry
  (inferred need; at least 44 by 44 CSS pixels).

How checked: an automated accessibility check in CI for the web app (SOC-6), plus a manual
keyboard and screen-reader pass on each resident and guard journey before the pilot.

## 2. Localisation

- **Initial language set:** English, Hindi, and the official language of the pilot society's
  state (for example Marathi for a Maharashtra pilot). More languages are added only on demand.
- This resolves the earlier conflict: the archive promised 8 Indian languages
  (`archive/modules/module-4-gate-infra.md`, `archive/00-product-overview.md`), while SOC-124
  accepts "at least 3". **SOC-124 cites this page.** The guard UI ships the three languages above.
- All user-facing text comes from message files. No text is built by joining translated pieces.
- **Numbers:** Indian digit grouping, for example `₹1,23,456.00`. The API always sends integer
  paise (see [API conventions](../api/conventions.md)); the client formats them.
- **Dates:** shown as day, month, year (for example `23 Nov 2026`) in the society's timezone.
  The API sends society-local dates and UTC instants (PLT-07, SOC-23).
- **Names:** stored as entered. No first-name or last-name split is assumed.

## 3. Low-bandwidth budgets for the guard app

Gates often have weak mobile signal. These budgets are hypotheses for SOC-122 to measure on the
reference device.

| Budget | Hypothesis |
|---|---|
| Reference network | 3G-class link: about 400 kbps down, 400 ms round trip, with drop-outs |
| One check-in request (no photo) | 10 KB or less, request and response together |
| Visitor photo upload | Compressed on the device to 100 KB or less before upload |
| Sync after reconnect | Sent in batches; one batch is 100 KB or less and can be resumed |
| App update | Never required to complete a check-in; the app keeps working on the old version |
| Offline | Pre-approved passes and staff passcodes still decide locally (GATE-03) |

## 4. Targets

| Target | Value | Owner | How measured | Status |
|---|---|---|---|---|
| Availability | 99.5% per calendar month, pilot | SOC-41 (observability) | External uptime probe on `/health` every minute; monthly report. Planned maintenance counts as downtime. | HYPOTHESIS |
| Region | Single Indian cloud region for the pilot | SOC-1 (platform) | Deployment record | HYPOTHESIS |
| Recovery point objective (RPO) | 15 minutes of data at most | SOC-1 (platform) | Managed PostgreSQL point-in-time recovery; checked by the restore drill | HYPOTHESIS |
| Recovery time objective (RTO) | 4 hours to restore service | SOC-1 (platform) | Restore drill: restore into a fresh environment and time it end to end | HYPOTHESIS |
| Restore drill | Run once before the pilot, then each quarter | SOC-1 (platform) | Drill record with date, RPO and RTO achieved, and any deletion records re-applied (PLT-13) | HYPOTHESIS |
| Gate local decision | p95 1.5 s or less | SOC-122 (gate) | Defined as in GATE-12: p95 from scan to on-screen decision, on the local path, on the named reference device, with N passes cached. SOC-122 names the device and N. | HYPOTHESIS |
| API read, indexed list or single record | p95 500 ms or less at the server | SOC-41 (observability) | Server request-duration metrics, pilot traffic | HYPOTHESIS |
| API state change | p95 1 s or less at the server | SOC-41 (observability) | Server request-duration metrics, pilot traffic | HYPOTHESIS |
| Financial statement, short range | p95 2 s or less | SOC-105 (treasury) | Load test with one year of ledger lines; longer ranges move to report runs (SOC-25) | HYPOTHESIS |
| Assistant answer | p95 2.5 s or less end to end | SOC-181 (copilot) | Timed test set of committee questions | HYPOTHESIS |
| Outbox lag | Oldest pending event 30 s or less | SOC-41 (observability) | Metric on the oldest unprocessed outbox row | HYPOTHESIS |

The pilot does not promise multi-region failover. A second region is a later scale step and needs
its own measured targets.

## 5. Documents that carried conflicting numbers

These documents stated other targets. They now point here or are archived:

- `docs/archive/00-product-overview.md` — 99.95% availability, Mumbai and Hyderabad regions.
- `docs/delivery/development-plan.md` — 99.5% pilot on Mumbai, 99.95% for a later phase.
- `docs/archive/01-architecture.md` and `docs/archive/delivery/testing-strategy.md` — 99.95%
  availability (archived; historical).
- `docs/04-the-6-modules.md` — gate check-in "under 1.5 seconds even with no connection". The
  precise definition is GATE-12 above.
- `docs/archive/modules/module-4-gate-infra.md` — 8 languages.
- `docs/jira/backlog.md` SOC-124 — "at least 3 languages".
- The root `index.html` — 99.5% uptime and "Mumbai & Hyderabad regions". It is not changed by this
  page.
