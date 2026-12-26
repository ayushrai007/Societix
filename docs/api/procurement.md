# Procurement API (SOC-115)

Purchase requests, vendor quotations and, in part 2, purchase orders and goods receipts. A request
says what the society wants to buy. Quotations from vendors in the vendor master (SOC-112, DNC-14)
are recorded against it. One quotation is selected and the request is submitted: the request's lines,
every quotation and the selected one freeze, and an approval round opens through the approval
engine (SOC-114) under the subject type `PURCHASE_REQUEST`. An approved request can then be ordered
(part 2).

This page is the design for the whole ticket. **Part 1** (this PR) builds requests, quotations,
submission, approval, rejection and cancellation. **Part 2** builds purchase orders, goods receipts and
the over-receipt approval; its sections are marked *Part 2* and are not built yet. See the split plan in
[SOC-115](../tasks/SOC-115.md).

All endpoints need a verified Firebase ID token with Societix `tenantId`, `userId`, `roles` and
`authorizationVersion` claims and an approved membership in that society. The society is always the
token's verified society ([request society context](request-tenancy.md)). A request or quotation of
another society returns `404`. Errors use `application/problem+json` with the codes
`SOC-400-VALIDATION-PURCHASE-REQUEST`, `SOC-404-NOT-FOUND-PURCHASE-REQUEST`,
`SOC-404-NOT-FOUND-QUOTATION`, `SOC-409-INVALID-TRANSITION-PURCHASE-REQUEST` and the shared codes
([conventions](conventions.md#error-code-catalogue)).

## Roles

| Who | Roles | May |
|---|---|---|
| Makers | `TREASURER`, `SECRETARY`, `ACCOUNTANT` | Raise and edit requests, record and edit quotations, submit, cancel |
| Readers | the makers, `COMMITTEE_MEMBER`, `AUDITOR` | Read requests, quotations, revisions and quotation documents |
| Approvers | `COMMITTEE_MEMBER`, `SECRETARY`, `TREASURER` through the [approvals inbox](approvals.md) | Approve or reject a submitted request; never the person who raised or submitted it |

A `FACILITY_MANAGER` has no access yet: it has no finance access anywhere (SOC-51).

## Endpoints (part 1)

| Method | Path | Role | Result |
|---|---|---|---|
| `POST` | `/api/v1/purchase-requests` with `Idempotency-Key` | makers | `201`, status `DRAFT`, revision 1 |
| `GET` | `/api/v1/purchase-requests?status=&page=&size=` | readers | `200`, `{items, page, size}`, newest first |
| `GET` | `/api/v1/purchase-requests/{requestId}` | readers | `200`, the request with its lines and submitted revisions |
| `PUT` | `/api/v1/purchase-requests/{requestId}` with `expectedVersion` | makers | `200`, header and lines replaced; `DRAFT` only |
| `POST` | `/api/v1/purchase-requests/{requestId}/quotations` with `Idempotency-Key` | makers | `201`, status `RECEIVED`; request `DRAFT` only |
| `GET` | `/api/v1/purchase-requests/{requestId}/quotations` | readers | `200`, `{items, nextCursor: null}`, every quotation with its lines |
| `GET` | `/api/v1/purchase-requests/{requestId}/quotations/{quotationId}` | readers | `200`, one quotation with its lines |
| `PUT` | `/api/v1/purchase-requests/{requestId}/quotations/{quotationId}` with `expectedVersion` | makers | `200`, terms and lines replaced; request `DRAFT` only |
| `POST` | `/api/v1/purchase-requests/{requestId}/quotations/{quotationId}/status` with `expectedVersion` | makers | `200`, the quotation's new status; request `DRAFT` only |
| `POST` | `/api/v1/purchase-requests/{requestId}/quotations/{quotationId}/reconfirm` with `expectedVersion` | makers | `200`, `needsReconfirmation` cleared; request `DRAFT` only |
| `GET` | `/api/v1/purchase-requests/{requestId}/quotations/{quotationId}/document` | readers | `200`, a 5-minute download grant, logged in the access log |
| `POST` | `/api/v1/purchase-requests/{requestId}/submit` with `Idempotency-Key` and `expectedVersion` | makers | `200`, status `SUBMITTED`, an approval round opened |
| `POST` | `/api/v1/purchase-requests/{requestId}/cancel` with `Idempotency-Key`, `expectedVersion` and `reason` | makers | `200`, status `CANCELLED` |
| `GET` | `/api/v1/purchase-requests/{requestId}/revisions/{revision}` | readers | `200`, the terms frozen at that submission |

Approval and rejection use `POST /api/v1/approvals/{roundId}/decisions`; there is no approve endpoint
on the request itself.

## Purchase request

```mermaid
stateDiagram-v2
    [*] --> DRAFT: raise (revision 1)
    DRAFT --> DRAFT: edit header, lines, quotations
    DRAFT --> SUBMITTED: submit (terms and approvers freeze)
    SUBMITTED --> APPROVED: last approval level approves
    SUBMITTED --> DRAFT: approver rejects (revision + 1)
    DRAFT --> CANCELLED: cancel
    SUBMITTED --> CANCELLED: cancel (round closed)
    APPROVED --> CANCELLED: cancel (no live purchase order, part 2)
    APPROVED --> ORDERED: purchase order issued (part 2)
    ORDERED --> CLOSED: every order line received or closed (part 2)
    CANCELLED --> [*]
    CLOSED --> [*]
```

```json
{
  "title": "Replace terrace water pump",
  "kind": "GOODS",
  "priority": "HIGH",
  "neededBy": "2027-01-15",
  "description": "Pump 2 has failed twice this month",
  "lines": [
    {"description": "1.5 HP monoblock pump", "qty": 1, "uom": "NOS", "estRateMinor": 1850000, "hsnSac": "8413"},
    {"description": "Installation", "qty": 1, "uom": "JOB", "estRateMinor": 250000, "hsnSac": "9987"}
  ]
}
```

A `PUT` sends each line to keep with its `id` from the response:
`{"id": "uuid of the line", "description": "1.5 HP monoblock pump", "qty": 2, ...}`.

- `kind` is `SERVICE`, `GOODS` or `ASSET`. `priority` is `LOW`, `NORMAL`, `HIGH` or `URGENT`.
- 1 to 100 lines. `qty` has at most 3 decimals and is positive; `uom` is 1 to 20 characters;
  `estRateMinor` is paise and not negative; `hsnSac` is optional, 4 to 8 digits.
- Each line's estimate is `round(qty × estRateMinor)` (half up). `estimatedMinor` is their sum; the
  database computes both and checks the total.
- `number` is a running number per society (`1`, `2`, ...), shown as `PR-<number>`.
- `revision` starts at 1 and goes up by one each time an approver rejects the request. `version` goes
  up with every change to the request **or to any of its quotations**, so a submit against the version
  the maker saw cannot submit terms the maker has not seen.
- `PUT` replaces the header and all lines. It needs `DRAFT`; otherwise
  `409 SOC-409-INVALID-TRANSITION-PURCHASE-REQUEST`.

### Line identity and reconfirmation

Every line has an `id` that stays the same through every edit of the draft; `lineNo` is only its
position. A quotation line prices a request line by that id (`requestLineId`), never by its position,
so an edit can never make a quotation price a different item.

- In `PUT`, a line sent with the `id` of a current line keeps that id and is updated in place; a line
  without `id` is new; a current line left out is **removed**. An `id` that is not a current line of
  this request, or one sent twice, is `400`. A removed line is kept (with `removed_at`) and never
  deleted, so a quotation and an earlier revision still show what they priced; it is no longer one of
  the request's lines or part of its estimate.
- **Reordering** lines with their ids, or changing only a line's estimate or HSN/SAC, keeps every
  quotation as it is. Each quoted line's `requestLineNo` shows the line's new position.
- **Removing** a line, or changing its `description`, `qty` or `uom`, sets `needsReconfirmation` on
  every quotation that prices it. The database does this in the same transaction as the edit.
- A quotation that needs reconfirmation does not count towards `procurement.min_quotations` and
  cannot be selected (`409`). If it is already `SELECTED`, it stays selected but submission is refused
  until it is reconfirmed.
- `POST .../reconfirm` with `{"expectedVersion": 4}` confirms that the vendor's prices still stand for
  the current lines. It is refused (`409`) while the quotation prices a removed line: then `PUT` the
  quotation with lines that price current lines, which also clears the flag. Reconfirming a quotation
  that does not need it returns it unchanged.
- At submission the selected quotation must not need reconfirmation and every line of it that names a
  request line must name a current line of this request; the database checks the same when the
  request moves to `SUBMITTED`. A new request line does not flag existing quotations; a quotation that
  does not price it simply has no line for it.

## Quotation

```mermaid
stateDiagram-v2
    [*] --> RECEIVED: record (request DRAFT)
    RECEIVED --> SHORTLISTED
    SHORTLISTED --> RECEIVED
    RECEIVED --> SELECTED
    SHORTLISTED --> SELECTED
    SELECTED --> SHORTLISTED: unselect
    RECEIVED --> REJECTED
    SHORTLISTED --> REJECTED
    REJECTED --> RECEIVED: reinstate
    note right of SELECTED
        At most one per request.
        Every status change and edit
        needs the request in DRAFT;
        at submission all quotations freeze.
    end note
```

```json
{
  "vendorId": "uuid of an ACTIVE vendor",
  "vendorQuoteRef": "Q-4471",
  "quoteDate": "2026-12-20",
  "validUntil": "2027-01-19",
  "paymentTerms": "50% advance, balance on installation",
  "deliveryTerms": "Within 7 days of order",
  "documentId": "uuid of an uploaded CONTRACT file, or null",
  "lines": [
    {"requestLineId": "uuid of request line 1", "description": "1.5 HP monoblock pump", "hsnSac": "8413", "qty": 1, "uom": "NOS",
     "rateMinor": 1800000, "discountMinor": 50000, "cgstMinor": 157500, "sgstMinor": 157500, "igstMinor": 0}
  ]
}
```

- One quotation per vendor per request (`409 SOC-409-CONFLICT` for a second). The vendor must be
  `ACTIVE`.
- 1 to 100 lines. A line's `taxableMinor` is `round(qty × rateMinor) − discountMinor` and is not
  negative. GST is either intra-state (`cgstMinor` and `sgstMinor`) or inter-state (`igstMinor`), never
  both. `lineTotalMinor` is taxable plus GST. `requestLineId`, when given, names the current request
  line the quoted line prices, so lines can be compared across vendors. `requestLineNo` may be sent
  instead; it is turned into that line's id when the quotation is recorded, and if both are sent they
  must name the same line. Responses carry both: `requestLineNo` is the line's current position, empty
  once the line is removed.
- `needsReconfirmation` is set when a request line the quotation prices was removed or changed
  ([line identity](#line-identity-and-reconfirmation)); a `PUT` of the quotation clears it.
- The quotation's `amountMinor` is the sum of taxable amounts and `gstMinor` the sum of GST; the
  database checks both against the lines. `totalMinor` is their sum.
- `documentId` is a file uploaded through `/api/v1/uploads` with purpose `CONTRACT` by the same member;
  it then belongs to the quotation and is downloaded only through
  `GET .../quotations/{quotationId}/document`. An update may name a new document; leaving
  `documentId` empty keeps the current one, so a document is never removed.
- The status endpoint takes `{"status": "SELECTED", "expectedVersion": 2}`. Selecting a second
  quotation while one is `SELECTED` returns `409 SOC-409-INVALID-TRANSITION-PURCHASE-REQUEST`;
  unselect the first.
- A quotation is never deleted. While its request is not `DRAFT` it cannot change at all, in the API
  or in the database.

### Reading quotation rows (SOC-183)

`GET /api/v1/purchase-requests/{requestId}/quotations` returns every quotation of the request as
structured rows: the vendor, dates, terms, totals, status and `needsReconfirmation`, and each line
with its request line (`requestLineId` and current `requestLineNo`),
HSN/SAC, quantity, rate, discount, taxable amount and GST. Inside the backend the treasury module
exposes the same rows through `com.societix.treasury.procurement.ProcurementQuotations`
(named interface `procurement`), which the copilot's tender comparison (SOC-183) reads instead of
free text. A capex resolution (SOC-163) can later point at an approved request's frozen revision.

## Submission: what freezes

`POST /submit` with `{"expectedVersion": 7}` checks, in one transaction under the request's lock:

1. The request is `DRAFT` and `expectedVersion` is its current version.
2. It has at least `procurement.min_quotations` quotations from different vendors that are not
   `REJECTED`, do not need reconfirmation, and each have a document attached. The setting is a
   [society setting](society-settings.md), default **3**, 1 to 10, written by the `SECRETARY`.
3. Exactly one quotation is `SELECTED`, it does not need reconfirmation, every line of it that names a
   request line names a current line of this request, its vendor is still `ACTIVE`, and it is valid
   today (`validUntil` empty or not before today in the society's calendar).

It then writes revision `n` of the request: the header, every line, every quotation with its lines and
status, the selected quotation, the quotation count, the minimum and the setting version it came from,
as JSON with its SHA-256. It opens an approval round for `PURCHASE_REQUEST` with that SHA-256 as the
subject digest, the selected quotation's `totalMinor` as the amount and the submitter as the maker.
The round pins the approval policy version current at that moment, so **approvers freeze too**: a
later policy change does not touch the round. The revision records the round, the policy and its
version.

From then on the database refuses any change to the request's header and lines, its quotations and
their lines, until a rejection returns it to `DRAFT`. A failed submission changes nothing.

## Approval and rejection

The approvals inbox lists the round like any other. `POST /api/v1/approvals/{roundId}/decisions` runs
through the request's own handler, which locks the request and checks that the live terms still match
the round's digest. The person who raised the request and the person who submitted it cannot decide
(`409`).

- Enough approvals at every applicable level: the request is `APPROVED` and the revision's outcome is
  `APPROVED`.
- A rejection (with a reason): the revision's outcome is `REJECTED` with the reason and decider, and
  the request goes back to `DRAFT` as revision `n + 1`. Lines and quotations can be changed again, and
  the next submission writes revision `n + 1` and opens a new round. Earlier revisions never change.

## Cancellation (guarded)

`POST /cancel` with `{"expectedVersion": 8, "reason": "Pump repaired under warranty"}` needs a reason
(1 to 500 characters) and the current version.

| From | Allowed | Effect |
|---|---|---|
| `DRAFT` | yes | `CANCELLED` |
| `SUBMITTED` | yes | `CANCELLED`; the pending round is `CLOSED` and the revision's outcome is `CANCELLED` |
| `APPROVED` | yes, while no purchase order is live (part 2 adds that check) | `CANCELLED` |
| `CANCELLED` | a repeat with the same key replays; otherwise `409` | none |

A cancelled request never changes again, and nothing in procurement is ever deleted.

## Revisions

`GET /revisions/{n}` returns `revision`, `terms` (the JSON frozen at submission), `termsDigest`,
`amountMinor`, `selectedQuotationId`, `quotationCount`, `minQuotations`, `minQuotationsSettingVersion`,
`submittedBy`, `submittedAt`, `approvalRoundId`, `policyId`, `policyVersion`, `outcome` (`PENDING`,
`APPROVED`, `REJECTED` or `CANCELLED`), `decidedBy`, `decidedAt` and `decisionReason`. Only the outcome
fields change, once.

## Audit and events

Status changes write the audit chain with resource type `purchase_request`:
`PURCHASE_REQUEST_SUBMITTED`, `PURCHASE_REQUEST_APPROVED`, `PURCHASE_REQUEST_RETURNED` (rejected
back to draft) and `PURCHASE_REQUEST_CANCELLED`. The outbox gets `treasury.purchase-request.submitted`,
`.approved`, `.returned` and `.cancelled`, all `AUDIT_ONLY`; the request and its revisions are the
record ([events](events.md)).

## Purchase orders *(Part 2)*

```mermaid
stateDiagram-v2
    [*] --> DRAFT: from an approved request's selected quotation, or standalone
    DRAFT --> ISSUED: approved through SOC-114 (subject PURCHASE_ORDER)
    DRAFT --> CANCELLED
    ISSUED --> PART_RECEIVED: a receipt for some of the ordered quantity
    PART_RECEIVED --> RECEIVED: every line fully received
    ISSUED --> RECEIVED
    ISSUED --> CANCELLED: nothing received
    PART_RECEIVED --> CLOSED: remaining quantity closed short
    RECEIVED --> CLOSED
```

`purchase_order(number, vendor_id, request_id NULL, quotation_id NULL, order_date, status, revision)` and
`purchase_order_line(hsn_sac, qty, uom, rate_minor, discount_minor, cgst_minor, sgst_minor, igst_minor)`.
An order from a request copies the selected quotation's frozen lines; an amendment after issue is a new
revision approved again. A vendor bill's `poId` (SOC-113) then points at an order.

## Goods receipts *(Part 2)*

```mermaid
stateDiagram-v2
    [*] --> RECORDED: quantities within what remains on each order line
    [*] --> PENDING_APPROVAL: a line exceeds what remains
    PENDING_APPROVAL --> RECORDED: over-receipt approved (subject GOODS_RECEIPT)
    PENDING_APPROVAL --> REJECTED: over-receipt rejected
    RECORDED --> REVERSED: receipt reversed
```

`goods_receipt` and `goods_receipt_line(order_line_no, qty_received)`. A receipt cannot exceed the
remaining ordered quantity of a line (ordered less received in `RECORDED` receipts) unless the excess
is approved separately; the database enforces the limit for a receipt without that approval.
