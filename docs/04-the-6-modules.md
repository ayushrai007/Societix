# 04 — The 6 Modules

**What this is:** a short, plain explanation of each of the 6 parts of Societix — the problem it
solves and what it does.
**Who should read it:** everyone, to understand the product. When you actually build a module, follow
the link at the end of its section to the detailed spec in the archive.

Each module is a folder in the backend with a clear boundary. Terms are explained on first use; all
of them are also in the [Glossary](06-glossary.md).

Each capability below is marked **Built** (on `master`), **In PR** (an open pull request) or
**Planned** (a backlog ticket), so this page promises only what is or will be built. The
[NoBrokerHood comparison register](reviews/nobrokerhood-comparison-changes.md) records why the
2026-12 review changed parts of this page (item ids such as FIN-19 point into it).

---

## M1 — Treasury (the money) {#m1}

**The problem:** the Treasurer spends hours every month creating bills, chasing payments, and
matching money to flats in a spreadsheet.

**What it does:**
- **Creates bills each month** *(Planned, SOC-101)*. A bill run is previewed before it is posted.
  Different societies charge differently (flat rate, by carpet or super area, by flat type, by
  allotted parking slot, and later by water usage); the "billing engine" handles those formulas, and
  each bill records who owes it and carries GST where it applies.
- **Collects payments automatically on the happy path** *(Planned, SOC-102/103)*. Each flat gets
  its own payment number/address (a **VAN** / **UPI VPA**). When money arrives there, we know which
  flat paid and settle its bill without manual matching. **It is not zero-touch for everything:**
  cheques, cash, transfers to the society's own bank account, bounces, disputes and unmatched money
  go to an exception queue the Treasurer works through *(Planned, SOC-107/108)*.
- **Chases defaulters by rule** *(Planned, SOC-104)*. A reminder sequence (the **cadence**) runs by
  itself from a configurable rule table (defaults: a nudge on day 1, an SMS/call on day 10, a
  firmer reminder on day 15, a formal notice on day 30). Reminders only send messages; interest and
  late fees are separate dated `interest_rule`s from the society's registered bylaws, which Societix
  does not assume. Reminders stop when the member pays, disputes or is deferred. Essential services
  are never cut for defaulters.
- **Lets mistakes be corrected without deleting anything** *(Planned, SOC-101/109)*: cancellations,
  credit and debit notes and manual vouchers are reversals with their own journals.
- **Keeps proper accounts** using a **double-entry ledger** (the standard accounting method where
  every transaction is recorded as a matching debit and credit, so the books always balance)
  *(Built, SOC-100 part 1)*. It produces the trial balance, P&L (to be shown as income & expenditure) and balance sheet
  *(Built, SOC-105)*; the fuller statutory pack follows *(Planned, SOC-110)*.
- **Organises the books into accounting periods** (monthly by default, or one per April–March
  financial year, or custom ranges) *(In PR #43 and #44, SOC-100 part 2)*. Periods will be
  created automatically. The Treasurer closes each one and a second person confirms, so finished months
  can't be quietly changed.
- **Pays vendors safely** with **maker-checker** approval (one person requests, another approves) and
  tracks the relevant taxes (TDS/GST) *(Built, SOC-106; execution needs SOC-100 part 2; the full
  lifecycle and a vendor master are Planned, SOC-111/112)*.

Worked journal examples: [`api/billing-journals.md`](api/billing-journals.md). Planned billing
contract: [`api/billing.md`](api/billing.md).

**Why it matters:** this is the single biggest time-saver for the committee and the feature that
makes societies want to pay for Societix. We build it first.

➡️ Deep detail: [`archive/modules/module-1-treasury-erp.md`](archive/modules/module-1-treasury-erp.md)
and the accounting internals in [`archive/deep-dives/dd-01-double-entry-ledger.md`](archive/deep-dives/dd-01-double-entry-ledger.md).

---

## M2 — Governance & e-AGM (meetings and voting) {#m2}

**The problem:** the annual meeting (**AGM**) is a legal event with strict rules — notices must go
out a set number of days ahead, enough people must attend (**quorum**) for votes to count, and vote-
counting by show-of-hands is disputable.

**What it does:**
- Sends the legally-required **meeting notices** and proves they were delivered *(In PR #38,
  SOC-160)*. Recording reading separately from delivery is planned but not decided (GOV-02, SOC-33,
  proposed): only delivery to the registered channel would be the proof, and "read" extra evidence.
- Tracks attendance live so the committee knows when **quorum** is met and voting can begin
  (including votes delegated to others — **proxies**).
- Runs **secret, verifiable online voting**: no member, committee member or auditor can see how you
  voted, but the final count can be proven correct and can't be tampered with unnoticed. In this release
  someone with full database access could still match a vote to its voter
  ([who it is secret from](api/e-voting.md#trust-model-and-limits)). (The clever cryptography for this is
  in the archive — you don't need it to understand the feature.)
- Produces a clean **handover pack** when one committee hands over to the next *(In PR #39,
  SOC-164)*.
- Keeps the society's **documents** (bylaws, registration, audit reports, minutes) and general
  **circulars** and **non-binding polls** *(Planned, SOC-165..168)*.
- Counts votes **per flat from ownership records**, not from app roles, with a voter roll frozen
  when the notice goes out *(Planned, SOC-161/162, after SOC-17)*.

**Why it matters:** removes the biggest source of society disputes (meetings and votes). Built in
phase 2, after Treasury.

➡️ Active design: [`delivery/tasks/M2-governance-design.md`](delivery/tasks/M2-governance-design.md). Original reference: [`archive/modules/module-2-governance-agm.md`](archive/modules/module-2-governance-agm.md)
and the voting cryptography in [`archive/deep-dives/dd-03-crypto-evoting.md`](archive/deep-dives/dd-03-crypto-evoting.md).

---

## M3 — AI Copilot (the helpful assistant) {#m3}

**The problem:** committee members aren't accountants or lawyers, but they constantly need answers
from the society's finances and rulebook.

**What it does:**
- Answers **plain-English questions** about the society ("how much did we spend on the generator last
  quarter?", "which flats are over 60 days overdue?") without anyone writing a database query.
- **Drafts meeting minutes** automatically from notes.
- Looks up **society rules / state laws** and answers rule questions.
- Compares **vendor quotes** side by side.

**Build order** *(Planned, SOC-180..183)*: the first slice answers "how do I…?" questions from
Societix's own help articles, with links to the right screen. Financial questions come once
billing data exists. Answers always cite their sources or say they don't know; the assistant can
read only what the asking member may see, never writes data, and never raises a ticket on its own.

**How it works (briefly):** it uses **RAG** (Retrieval-Augmented Generation) — it first *finds* the
relevant society data, then asks an AI to *write* an answer based only on that data, with citations,
so it doesn't make things up. The searchable data lives right inside our Postgres database via the
**pgvector** plug-in (so no separate AI database to run).

**Why it matters:** a "wow" feature and a real time-saver — but not essential for day one, so it's a
phase-2 build.

➡️ Active design: [`delivery/tasks/M3-ai-copilot-design.md`](delivery/tasks/M3-ai-copilot-design.md). Original reference: [`archive/modules/module-3-ai-copilot.md`](archive/modules/module-3-ai-copilot.md)
and [`archive/deep-dives/dd-04-ai-copilot-rag.md`](archive/deep-dives/dd-04-ai-copilot-rag.md).

---

## M4 — Gate (visitor & security management) {#m4}

**The problem:** the security guard logs every visitor by hand in a register, and the gate is often
in a basement with no internet.

**What it does:**
- Logs **visitors** and notifies the resident for approval.
- Lets residents **pre-approve guests with a QR code** for fast entry.
- Reads **vehicle number plates** automatically (ANPR) for known vehicles.
- **Works offline.** The guard's tablet stores everything locally and syncs to the server
  when internet returns. A check-in on the local path must take under 1.5 seconds at the 95th
  percentile on the reference device (see [`standards/nfr.md`](standards/nfr.md)). Asking a resident
  needs the network; when nobody answers, a written society policy decides (deny, escalate, or the
  guard decides with a reason) — silence never means yes.
- Records **visitor categories, entrances and exits** so the society knows who is inside
  *(In PR #32 for flat routing; Planned, SOC-122/123 for the rest)*.

**How the offline magic works (briefly):** the tablet keeps its own small database and, on
reconnect, merges its changes with the server's automatically — using a technique called a **CRDT**
(a way of combining edits from two places without conflicts). You don't need to understand CRDTs to
build most of the gate app; just know the sync layer handles merging for us.

**Why it matters:** it's the feature residents interact with daily, and "works offline" is a genuine
differentiator. Built in phase 1 alongside Treasury.

➡️ Active design: [`delivery/tasks/M4-gate-design.md`](delivery/tasks/M4-gate-design.md). Original reference: [`archive/modules/module-4-gate-infra.md`](archive/modules/module-4-gate-infra.md)
and the offline sync in [`archive/deep-dives/dd-02-offline-gate-crdt.md`](archive/deep-dives/dd-02-offline-gate-crdt.md).

---

## M5 — Privacy Shield (data protection) {#m5}

**The problem:** competitors monetise resident data with ads and trackers. India's **DPDP Act** (its
GDPR-equivalent data-protection law) makes that legally dangerous, and residents hate it.

**What it does:**
- **Guarantees no ads and no third-party trackers** — and we check this automatically so one can
  never sneak in. The rule and the blocked list are in
  [`privacy/no-ads-no-trackers.md`](privacy/no-ads-no-trackers.md); the check runs on every pull
  request (SOC-140).
- **Auto-deletes visitor data** (names, photos, phone numbers, vehicle numbers) 30 days after the
  visit ends, or after arrival if nobody recorded the end, so nothing is hoarded. A society may choose
  a shorter window, never a longer one.
- Gives members their **data rights** (access, correction, erasure, grievance, nomination): a member
  raises a request, the Secretary answers it by its due date, and an approved erasure removes a former
  member's personal data and leaves a record that is applied again after a restore *(Built, SOC-143;
  [API](api/privacy-requests.md), [data map](privacy/data-map.md), [restore drill](privacy/restore-drill.md))*.
  Every reveal of a phone number and every export is logged *(SOC-144)*.
- Lets residents **control who sees their details** (e.g. hide their phone number in the directory)
  without losing access.

**Why it matters:** it's our brand promise *and* our legal shield. It's **not** a "phase" — it's
built in from day one and checked in every piece of work we ship.

➡️ Active design: [`delivery/tasks/M5-privacy-design.md`](delivery/tasks/M5-privacy-design.md). Original reference: [`archive/modules/module-5-privacy-shield.md`](archive/modules/module-5-privacy-shield.md)
and [`archive/05-security-compliance.md`](archive/05-security-compliance.md).

---

## M6 — Smart-Switch Migration (moving in) {#m6}

**The problem:** a society won't switch to us if it means abandoning years of accounts and re-typing
every resident. Fear of migration is the #1 reason they don't switch.

**What it does:**
- **Imports their old data** from the tools they use today — Tally (accounting software), Excel, or a
  competitor like MyGate.
- **Brings the full transaction history** *(Planned, SOC-200, after SOC-100 part 2)*, not just the
  balances on one date. Earlier years get their own accounting periods, which are closed once checked.
- **Keeps what it can't use yet.** The original file and any unmapped data are stored privately for
  later features. They are never part of the books.
- **Checks the imported books** against the originals *(Planned, SOC-202)*, so the Treasurer trusts the
  numbers.
- Supports a **parallel run** — running old and new side-by-side for a while — so switching over is
  risk-free.

**Why it matters:** it's what unblocks sales. Built in phase 2, once Treasury (which it feeds data
into) is solid.

➡️ Deep detail: [`archive/modules/module-6-smart-switch.md`](archive/modules/module-6-smart-switch.md).

---

## Operations modules (beyond the six)

The 2026-12 review found everyday society operations that the six modules do not cover. They are
deliberate, smaller modules, built only on top of the shared records (units, ownership, books):

- **Residents & units** *(Built, SOC-14; Planned, SOC-15..18 and SOC-60/61)*: one person may belong
  to several societies; ownership, residence and who pays are kept apart; blocks/wings are part of a
  flat's identity; move-in/move-out and ownership transfers are dated requests, so an owner who lets
  out a flat keeps their membership and vote, and old arrears never move to a buyer.
- **Helpdesk** *(Built, SOC-220; Planned, SOC-221/222)*: an operations module. Residents raise
  complaints for their flat or a common area. The `helpdesk` module owns the ticket tables and
  `/api/v1/tickets` (moved out of governance inside PR #39), and the handover pack reads open
  tickets only through its `open-tickets` interface. Tickets can be raised, assigned and moved
  through open, in progress, resolved and closed. Still planned: richer complaint tickets
  (SOC-221), and assignment rules, SLA timers and up to three escalation levels (SOC-222).
- **Amenities** *(Planned, SOC-240..242)*: booking the clubhouse, courts or guest rooms by slot,
  with optional approval, fees and refundable deposits. **Scope decision:** not in the first paid
  release; built after billing and receipts, because paid bookings need receipts and deposits.
- **Assets & maintenance** *(Built, SOC-260; Planned, SOC-261)*: an asset register
  ([API](api/assets.md)) and planned service schedules (lifts, fire systems, generators). **Scope decision:** register and schedules first;
  store inventory is later and mainly for large townships.
- **Parking & vehicles** *(Planned, SOC-126/127, in the Gate epic)*: a vehicle register (needed by
  number-plate reading and the MyGate import) and dated parking allotments.
- **Vendors & procurement** *(Planned, SOC-112..115, in the Treasury epic)*: one vendor master,
  vendor bills, reusable approval chains and purchase requests, quotations and orders.

Societix deliberately does **not** copy some comparator behaviour (ads and cross-selling, health
registries, deleting posted vouchers, gate data kept beyond 30 days, unbounded configuration, and
others). The full list is in the register's do-not-copy section.

## How they fit together

- **M1 Treasury** is the backbone — M2 (voting on fund spends) and M6 (importing old accounts) both
  build on its ledger.
- **M4 Gate** produces visitor data that **M5 Privacy** then auto-deletes after 30 days.
- **M5 Privacy** wraps around everything, always on.
- **M3 Copilot** reads from M1 and M2 once they exist.

Build order and ownership are in [05 — Building It](05-building-it.md).
