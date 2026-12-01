# SOC-30 — Notification service with channel adapters

> Paste this into Claude **after** loading `docs/codegen/00-playbook.md`,
> `01-conventions.md`, and `02-tech-blueprint.md` as context. Build only this task.

## Context
Backlog item **SOC-30** · component **Platform** · suggested sprint **S2** ·
size **3 point(s)** · priority **High**.

## Goal
A service that sends a message to a resident via an outbox event. Support in-app delivery and a WhatsApp Cloud API adapter behind a channel interface. Resolve the resident's encrypted phone from the SOC-11 identity account through that society's approved resident membership; use the active tenant transaction and PostgreSQL RLS. The outbox event carries the SOC-11 identity ID (`userId`), never the phone number. Send only a configured approved template. If provider configuration, approved membership, or provider delivery fails, fail visibly so the outbox retries and eventually parks the event rather than marking it delivered. Credentials must come from secret configuration; recipient and message content must never be logged.

## Preconditions (must already exist)
SOC-21.
If a precondition is missing, **stop and tell me** instead of building around it.

## Deliverables
Produce the code **and tests** for this task, following the per-task loop in the playbook
(restate → plan files → code → tests → how to verify → self-review). Deliverables must satisfy
every acceptance criterion below. Keep strictly to this task's scope.

## Acceptance criteria (all must be demonstrably met)
- a module can request 'notify resident X'
- in-app delivery works and is idempotent
- configured WhatsApp delivery decrypts a SOC-11 verified phone for an approved resident membership in the society boundary and sends the approved template
- missing configuration, missing/unapproved/non-resident membership, and provider failures surface through the outbox retry/parking path
- WhatsApp request construction correlates delivery with the outbox event ID; tests verify request construction, failures, and no credential/recipient/message logging
- sending is triggered by an outbox event (decoupled)

## Tests to write
- Tests that map 1:1 to the acceptance criteria above (name which test proves which criterion).
- Use Testcontainers (real Postgres/Redis) for anything touching the DB, RLS, or the outbox.




## Out of scope
Anything not required by the acceptance criteria, and anything owned by a later backlog task.
Do not refactor unrelated code.

## Before you finish
Run the self-review checklist from `00-playbook.md` and report the result honestly — including
anything you could not complete or any assumption you made.

## SOC-11 integration contract
Use SOC-11's `identity_account.phone_number_cipher`, `PhoneNumberProtector`, and
`society_membership`. The request's `residentId` is the SOC-11 identity ID (`userId` claim), not
the `membershipId`. Query only an `APPROVED` `RESIDENT` membership for that identity and society
inside the active outbox transaction; decrypt in memory and never persist/log plaintext. Do not add
a second resident table or copy phone numbers into the outbox. The configured approved WhatsApp
template must have two body placeholders corresponding to title and message body.
