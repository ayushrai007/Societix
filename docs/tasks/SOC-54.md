# SOC-54 — Every Location header resolves

Merge state: **Open**, not merged.

## What was built

- `GET /api/v1/societies/{id}` in `SocietyController`, backed by `SocietyOnboardingService.find`. A
  platform administrator reads any society under an explicit operator tenant binding. Anyone else reads
  only the society of their verified token; every other id returns `404`, the same as an id that does
  not exist.
- `LocationFollower` (test code), registered on every MockMvc by `TestcontainersConfiguration`. After
  each request that returns `201`, it requests the `Location` as the same caller and fails the test if
  the answer is not `200`, or if the `201` has no `Location`. `POST /api/v1/payouts` is excepted until
  SOC-111 adds `GET /api/v1/payouts/{id}`.

## Acceptance criteria

| Criterion | Test |
|---|---|
| GET works for a platform admin and for a member of that society, and returns 404 otherwise | `SocietyOnboardingIT.platformAdminCanReadAnySociety`, `memberCanReadOwnSocietyOnly`, `unknownSocietyIsNotFoundForPlatformAdmin`, `anonymousCallerCannotReadASociety` |
| A generic test follows the Location of every 201 and fails when it does not resolve | `LocationFollower` runs in every MockMvc integration test; `LocationFollowerTest` shows it passes for a resolving Location and fails for a missing one or a `404` |

## Known limits

- The follower only sees `201`s that some MockMvc test triggers. An endpoint with no integration test
  is not checked.
- The payout exception must be removed by SOC-111.
