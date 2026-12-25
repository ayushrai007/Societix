# Web-app rules

Rules every Societix web surface follows: the marketing and demo page at the repository root today,
and the resident and committee web apps when they are built (after 1 January 2027). API shapes are
in [the API conventions](../api/conventions.md); accessibility, languages and performance targets
are in [the non-functional requirements](nfr.md).

## 1. Confirmed state only

- **A success state is shown only from a server response.** A screen says "paid", "vote cast",
  "invited" or "sent" only after the API confirmed it with a `2xx` response for that action.
- **Accepted is not done.** After a `202` the screen says the request was received and shows the
  status from the status link, not a success.
- **No optimistic success for money, votes or access.** A payment, a ballot, a gate decision and a
  role change wait for the server. A failed or timed-out request shows the problem and the
  `traceId`, never a success.
- **Reads show their age.** A figure that can be stale carries its as-of time.

## 2. Simulated behaviour is labelled

- **Label it.** Anything that imitates a result without calling the API carries a visible
  `Demo · simulated` label next to the result, in the same view. This covers the demo page's
  payment, visitor pass, vote, copilot and booking-form flows (SOC-9, review item PLT-21).
- **Say what did not happen.** A simulated message states that nothing was sent, for example
  "No payment was made."
- **Never in a signed-in app.** Simulated flows live only on the demo page. A screen behind sign-in
  never simulates an outcome.

## 3. No personal data in the browser

- **Nothing personal in local storage, session storage, IndexedDB or cookies** set by page scripts.
  The demo page stores nothing at all.
- **A form that has no server endpoint collects nothing.** It is labelled as simulated and discards
  what was typed. Collecting contact details needs a real endpoint, a stated purpose and consent.

## 4. No ads, no trackers

- Web surfaces follow [no ads, no trackers](../privacy/no-ads-no-trackers.md): no advertising,
  analytics or marketing scripts, and no cross-selling in transactional or governance flows. The
  build checks this on every pull request.

## How the demo rules are checked

`scripts/demo-check/demo.test.mjs` runs on every pull request. It loads `app.js`, checks that every
action which imitates a result shows the label, and checks that submitting the booking form writes
nothing to storage and makes no network call.
