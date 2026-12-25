# SOC-15 — Membership in more than one society

Merge state: **Open**, not merged. Owner: Shree. Built by Aditya on 2026-12-20 so it does not wait.
Stacked on SOC-50 (#50); migration V29.

## What was built

- **V29** replaces the one-active-membership-per-identity index with one per society
  (`tenant_id, identity_id`), adds `identity_account.selected_society_id`, and back-fills it from each
  person's existing approved or suspended membership. The back-fill lifts forced RLS for the
  migration's transaction only, so it works under a non-superuser, non-`BYPASSRLS` deployer
  (`SelectedSocietyMigrationIT`). It also adds `identity_memberships(identity)`, a narrow
  `SECURITY DEFINER` function owned by the outbox queue-reader role that lists one identity's
  memberships across societies.
- **Token design.** The Firebase token stays society-scoped and names the selected society. Switching
  is a server-side selection followed by a claims rewrite and a token refresh. Recorded in
  [request-tenancy.md](../api/request-tenancy.md#choosing-a-society).
- **Filter.** `MembershipAuthorizationService` now also requires the token's society to be the
  person's selected society, so a token for any other society is refused with `403` at once.
- **Claims sync.** A first approval selects that society. A sync for a membership outside the
  selected society marks it synchronized without touching the token, so a second application or
  approval never overwrites the claims the person is using.
- **Endpoints.** `POST /api/v1/session/society` (`202`; `404` without an approved membership there)
  and `GET /api/v1/me/memberships` (one `CursorPage` with society name, type, status, roles, unit
  labels and `selected`). Both are outside the membership filter and take the person from the
  verified token subject.

## Acceptance criteria

| Criterion | Test |
|---|---|
| One identity can hold an approved membership in two societies; the second application no longer returns 409 | `MultiSocietyMembershipIT.personInTwoSocietiesUsesTheSelectedOneAndCanSwitch`; `aSecondActiveRequestInTheSameSocietyIsStillAConflict` keeps `409` inside one society |
| `POST /api/v1/session/society` selects a society that the filter validates against the current approved membership and authorization version; an unselected or unapproved society is denied | the switching test (token for the unselected society gets `403`, then `200` after selecting it, and the old society's token gets `403`); `selectingASocietyWithoutAnApprovedMembershipIsNotFound` (pending, never applied and unknown societies give `404`) |
| `GET /api/v1/me/memberships` lists each society with its roles and unit links | the switching test checks both societies' names, roles, unit labels and `selected` before and after the switch |
| A two-society test switches society, loses access to one society's units and keeps its original data; isolation holds | the switching test: each token sees only its own society's units, and society A's units and membership are unchanged after switching to B |
| membership-onboarding.md and request-tenancy.md describe choosing a society | both updated; conventions.md moved from planned to current |

Also: `pendingSecondApplicationDoesNotOverwriteTheSelectedSocietyClaims`, and repeating a selection
changes nothing (in the switching test).

## Notes and limits

- The criterion mentions keeping the original **bills**. Billing records (SOC-101) are not built on
  this branch, so the test checks the society's units and membership instead. Once bills exist, the
  same test can assert them.
- If a person's membership in their selected society is suspended or removed, they keep that
  selection until they choose another society. Their app should send them to `GET /me/memberships`
  when it gets `403`.
- Not built: a society picker in the apps, and per-society notification routing.
