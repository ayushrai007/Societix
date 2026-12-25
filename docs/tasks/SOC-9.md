# SOC-9 — Label simulated demo flows

Merge state: **Open**, not merged. Rules: [web-app rules](../standards/web-app.md).

## What was built

- The demo page (`index.html`, `app.js`) labels every flow that imitates a result:
  - a `Demo · simulated` banner inside the phone prototype, on every screen;
  - the same label on each message for pay, share pass, cast vote, copilot and auto-draft minutes,
    with wording that says nothing happened, for example "No payment was made.";
  - the same label on the booking form, before and after it is submitted.
- The booking form no longer stores anything. It used to keep name, society and contact in local
  storage under `societix_leads`; the page now removes that key on load. There is no endpoint to
  send a lead to, so the form discards what was typed and says so.
- `docs/standards/web-app.md`: the web-app rules, including "a success state is shown only from a
  server response".

## Acceptance criteria

| Criterion | Test (`scripts/demo-check/demo.test.mjs`) |
|---|---|
| Every simulated flow in the demo is visibly labelled as simulated | `every action that pretends to do something shows the simulated label`, `casting a vote reports a simulated outcome, not a success`, `the prototype and the booking form carry a visible label on the page` |
| The demo stores no personal data in local storage | `submitting the booking form stores and sends nothing`, `contacts saved by an earlier version are removed, and nothing writes to browser storage` |
| The web-app spec states that success is shown only from confirmed server state | `the web-app spec carries the confirmed-state rule` |

## Known limits

- **The booking form collects no leads.** The ticket allowed either removing the local capture or
  sending it to a real, consented endpoint. No such endpoint exists, so the capture was removed.
- **The tests run `app.js` against a minimal stand-in for the page**, not a real browser. Layout and
  colour of the labels were not checked automatically.
- **Sample figures on the marketing page** (for example "94.2% zero-touch matched") are covered by
  the prototype banner, not labelled one by one.
