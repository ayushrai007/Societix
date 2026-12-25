# SOC-33 — Message classes, quiet hours, digest and a READ delivery state

Merge state: **Open**, not merged. Owner: Ayush. Built by Aditya on 2026-12-20 so it does not wait.
Stacked on SOC-23 (#52), which supplies the society time zone; migration V31.

## What was built

- **Message classes.** `MessageClass` (`EMERGENCY`, `ACTION_REQUIRED`, `TRANSACTIONAL`, `COMMUNITY`) on
  `NotificationRequest` and in the `notification.requested` payload. Existing callers keep the
  five-argument constructor and get `TRANSACTIONAL`.
- **Quiet hours.** V31 adds `society.quiet_hours_start` and `quiet_hours_end` (22:00 to 07:00 by
  default), read in the society's V25 time zone by `QuietHours`. `TRANSACTIONAL` and `COMMUNITY`
  sends on WhatsApp or SMS wait until the window ends: at request through the outbox's
  `next_attempt_at`, and again at dispatch through `OutboxDeferral`, which the poller turns into a
  later due time without counting an attempt. In-app writes never wait. A fallback SMS inside quiet
  hours becomes its own event, due when the window ends, once.
- **Late callbacks.** Tests pin down the existing rule: `failed` after `SENT` is stored as `FAILED`
  and starts the fallback; nothing replaces `DELIVERED`, and a delivered message sends no fallback.
- **Switch.** `societix.notifications.quiet-hours-enabled` (default `true`). The test profile turns it
  off because quiet hours depend on the wall clock; the SOC-33 tests turn it on.

## Acceptance criteria

| Criterion | Test |
|---|---|
| `notification.requested` carries `message_class` | `NotificationQuietHoursIT.heldClassesOnWhatsAppAndSmsWaitForTheEndOfQuietHoursAndUrgentOnesDoNot` reads it from the stored payload; a request without one is `TRANSACTIONAL` |
| Non-urgent sends wait for the end of society quiet hours (default 22:00 to 07:00); `EMERGENCY` is never delayed | the same test (held classes are due at the window's end, urgent ones and in-app at once); `aSendThatBecomesDueInsideQuietHoursIsDeferredWithoutCountingAnAttempt`; `QuietHoursWindowTest` (overnight and same-day windows, edges, another zone) |
| If GOV-02 is accepted, `READ` with precedence | **Not built:** GOV-02 is still a proposal. Documented in events.md |
| events.md documents the class x channel matrix | events.md, "Message classes and quiet hours" |
| A failed callback after `SENT` or `ACCEPTED` is stored as `FAILED` and starts the fallback; it never replaces `DELIVERED` or `READ` | `aFailedCallbackAfterSentFallsBackAndNeverReplacesDelivered`; `aFallbackSmsInsideQuietHoursWaitsAsItsOwnEventOnce`. A provider-accepted send is `SENT` in `notification_delivery_attempt` |
| If GOV-02 is accepted, V14's status check is extended | **Not built**, as above |

## Not built

- The community digest (in the description, not the acceptance criteria).
- An endpoint to change quiet hours: the settings registry (SOC-53) will add it.
- `READ` as its own state, until GOV-02 is decided.

## Notes for other PRs

- #59 (SOC-32) also changes `NotificationRequest` (a `DeepLink`). Whichever merges second needs a
  small rebase so the record has both fields.
