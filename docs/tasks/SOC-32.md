# SOC-32 — Resident notification inbox with read state

Merge state: **Open**, not merged. Owner: Ayush. Built by Aditya on 2026-12-20 so it does not wait.
Stacked on SOC-50 (#50); migration V30.

## What was built

- **V30** adds `resident_notification.read_at`, `resource_type` and `resource_id` (both or neither; the
  type is a short lower-case word, never a URL), keyset indexes for the full and unread inbox, a
  trigger that keeps the first read time, and `GRANT UPDATE (read_at)` to the runtime role, which had
  no UPDATE before.
- **Deep link.** `NotificationRequest` takes an optional `DeepLink(resourceType, resourceId)`; it rides
  in the `notification.requested` payload and only the in-app channel stores it.
  `NotificationChannel` gained a default six-argument `send`, so the WhatsApp and SMS channels are
  unchanged. The five-argument `NotificationRequest` constructor still works.
- **Endpoints** under `/api/v1/me/notifications`: the keyset list (with `unread=true`), the unread
  count, mark one read and mark all read. See [notifications.md](../api/notifications.md).

## Acceptance criteria

| Criterion | Test |
|---|---|
| `GET /api/v1/me/notifications?cursor&unread=true` returns only the caller's notifications in keyset pages | `ResidentInboxIT.residentPagesTheirInboxNewestFirstAndFiltersUnread` (three pages of two, newest first; unread filter with and without a page limit; another resident sees only their own; a bad cursor gives `400`) |
| The unread count, mark one read and mark all read work and are idempotent | `readMarkersAndUnreadCountAreIdempotent` (a second read keeps the first `readAt`; a second read-all marks 0) |
| The runtime role may update only `read_at`; a resident cannot read or mark another resident's notification | `theRuntimeRoleMayUpdateOnlyTheReadTime` (column privileges, title update and delete denied, read time cannot be cleared); `aResidentCannotReadOrMarkAnotherResidentsOrSocietysNotification` (another resident's or society's item gives `404`, read-all leaves theirs unread) |

Also `aDeepLinkIsATypeAndIdNeverAUrl`.

## Notes

- Module producers do not pass a link yet; billing, helpdesk and payouts can add one when they send
  notifications.
- Message classes, quiet hours and the digest are SOC-33.
