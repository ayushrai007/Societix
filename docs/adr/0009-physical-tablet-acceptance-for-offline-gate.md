# ADR-0009: Physical tablet acceptance for offline gate

- **Status** Proposed
- **Date** 2026-12-17 (review request)
- **Deciders** Gate maintainers and PR reviewers

## Context

SOC-120, SOC-121, and SOC-122 deliver the offline Android gate workflow in PR #32. The automated
tests cover the SQLite store, the sync protocol, and backend routing. Physical device acceptance
for native SQLCipher storage, Firebase sign-in, and save-to-confirmation timing was requested under
[review finding B2](https://github.com/ayushrai007/Societix/pull/32#discussion_r4993982187).
The cloud workspace has no connected physical Android tablet. Automated checks cannot establish
on-device timing or verify the native storage and restart behavior.

## Decision

Defer the B2 physical tablet run to the existing SOC-120, SOC-121 and SOC-122 work when a reference
tablet is available. PR #32 can merge while B2 is pending. Record and review the results before
the gate app is deployed to a real society. Physical-device results remain unverified. Use the [device checklist](../../mobile/gate/README.md#device-acceptance-checklist)
when the run can be performed.

| Task | Evidence to record |
| --- | --- |
| [SOC-120](../tasks/SOC-120.md) | Tablet model, Android version, app build, successful Firebase sign-in, a check-in saved in airplane mode, and offline force-stop and relaunch with the cached flat searchable and the queued visit visible. |
| [SOC-121](../tasks/SOC-121.md) | Outage duration, number of check-ins queued, confirmation that each synced once after reconnection, and a stale-routing **Review and retry** round trip that preserves the saved visit. |
| [SOC-122](../tasks/SOC-122.md) | Device and build, database size, cached pass count, sample count and p95 from **Save check-in** to the saved confirmation, assessed against the 1.5-second target. Repeat from scan to local decision once SOC-123 adds passes. |

## Tracking and status

**B2 is deferred.** No physical-tablet results have been recorded. The [M4 backlog](../jira/backlog.md#epic-m4-gate-visitors-offline)
links to this follow-up. Record results in the existing task files when the hardware is available.

## Consequences

Automated CI remains evidence for store and sync behavior. Native acceptance requires a test tablet,
the Android development build, and a configured Firebase and backend test environment. The three
task records are the place to publish the results for review.

## Alternatives considered

An emulator can assist with Android smoke testing. The physical run supplies the device-specific
restart and timing evidence for the deferred run.
