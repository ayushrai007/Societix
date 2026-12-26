# Asset register API

SOC-260 records the equipment a society owns: lifts, pumps, generators, fire systems and their
parts. Each asset can point at its vendor, its maintenance contract and its ledger account. Planned
service schedules (SOC-261) build on it. Review items: INV-01, INV-02.

## Rules

- **Asset access.** `SECRETARY`, `TREASURER`, `COMMITTEE_MEMBER` and `FACILITY_MANAGER` can
  manage categories and assets, including retirement. `AUDITOR` has read-only access.
- **Financial fields.** Only committee roles can set or clear `purchaseCostMinor`,
  `depreciationRateBps` and `fixedAssetAccountId`. Auditors can read them. A facility manager
  with no other role receives no values for these fields, including on writes.
  Trying to set or clear them without a committee role returns `403`.
- **Retire, never delete.** A retired asset stays readable with its whole history, and nothing can
  change or remove it afterwards.
- **Every change is recorded.** Creating, changing, sending for repair, returning to service and
  retiring each add an entry to the asset's history, with who did it and when. The history cannot
  be edited.
- **Dates are whole days.** `purchasedOn`, `warrantyUntil` and `retiredOn` are dates such as
  `2026-12-25`. A value with a time of day is refused.
- **Money is in minor units.** `purchaseCostMinor` is a whole number of paise: Rs 1,84,500 is
  `18450000`. A fractional or negative amount is refused.
- **Society scope.** The society is the request's verified society
  ([request society context](request-tenancy.md)). Another society's record answers `404`, and
  cannot be used as a category, parent, vendor, contract or account.

## Endpoints

Errors use `application/problem+json`. Lists follow the [API conventions](conventions.md):
`{items, nextCursor}` with `limit` (default 50, at most 100) and an opaque `cursor`. A cursor that
was not issued by this endpoint answers `400 SOC-400-VALIDATION`.

| Method | Path | Result |
|---|---|---|
| `GET` | `/api/v1/asset-categories` | `{items, nextCursor: null}` for every category |
| `GET` | `/api/v1/asset-categories/{categoryId}` | One category |
| `POST` | `/api/v1/asset-categories` | `201` and the category. Needs `Idempotency-Key` |
| `GET` | `/api/v1/assets?status&categoryId&limit&cursor` | A page of assets in name order |
| `GET` | `/api/v1/assets/{assetId}` | One asset with its `history` |
| `POST` | `/api/v1/assets` | `201` and the asset. Needs `Idempotency-Key` |
| `PATCH` | `/api/v1/assets/{assetId}` | The changed asset |
| `POST` | `/api/v1/assets/{assetId}/retire` | The retired asset |

### Categories

`{ "name": "Lifts", "parentId": null }`. A name is unique within its level; a second category with
the same name there answers `409`, also when two requests arrive at the same moment: the database
constraint decides, so exactly one is created. Categories can nest, for example Lifts and, under it, Motors.

### Create an asset

```json
{
  "categoryId": "…",
  "name": "Fire alarm panel",
  "parentAssetId": null,
  "make": "Honeywell",
  "model": "FX-200",
  "serialNo": "HW-44120",
  "locationLabel": "Tower A, ground floor",
  "vendorId": "…",
  "amcContractId": "…",
  "purchasedOn": "2024-04-01",
  "purchaseCostMinor": 18450000,
  "warrantyUntil": "2027-03-31",
  "depreciationRateBps": 1500,
  "fixedAssetAccountId": 12
}
```

- Only `categoryId` and `name` are required.
- `parentAssetId` makes this asset a part of another, for example a motor inside a lift. A new
  parent must not be retired, and an asset cannot be a part of itself or of one of its own parts.
  Requests that set a parent run one at a time within a society, so two of them cannot together
  form a loop.
- `vendorId` is a vendor from the vendor master and `amcContractId` a vendor contract.
- `fixedAssetAccountId` must be an active ledger account of type `ASSET`.
- `depreciationRateBps` is the yearly rate in basis points, from 0 to 10000: `1500` is 15%.
- `status` may be `IN_SERVICE` (the default) or `UNDER_REPAIR`.
- A reference that does not exist in this society answers `400 SOC-400-VALIDATION`.

### Change an asset

`PATCH` with `expectedVersion` in the body, or an `If-Match` header such as `If-Match: "3"`:

```json
{ "expectedVersion": 3, "status": "UNDER_REPAIR", "note": "Radiator leak" }
```

- `name`, when sent, must not be blank; a blank one answers `400 SOC-400-VALIDATION`.
- A reference the asset already has is not checked again, so an asset stays editable after its
  parent retires or its category stops being used.
- Omitted fields and JSON `null` keep their values. Use `clearFields` to remove optional
  values. A blank string still clears optional text.
- You can clear `parentAssetId`, `make`, `model`, `serialNo`, `locationLabel`, `vendorId`,
  `amcContractId`, `purchasedOn`, `warrantyUntil` and the three financial fields (committee only).
  Unknown or required fields and setting and clearing the same field together return `400`.
- If the asset has changed since `expectedVersion`, the answer is `409 SOC-409-STALE-VERSION`.
- `status` moves between `IN_SERVICE` and `UNDER_REPAIR`. `note` is stored with the change.
- An asset cannot be made a part of itself or of one of its own parts.

For example, detach a motor and unlink its maintenance contract while keeping its history.

```json
{ "expectedVersion": 4, "clearFields": ["parentAssetId", "amcContractId"], "note": "Detached motor" }
```

### Retire an asset

`POST .../retire` with an optional body `{ "retiredOn": "2026-12-20", "note": "Replaced" }`.
`retiredOn` defaults to today in the society's time zone and must fall between the purchase
date (if known) and today, inclusive. A future date returns `400` without changing the asset, even
when it is already retired. Repeating retirement with no date or a date through today returns the
existing asset without adding history. A retired asset answers `409` to any further change and cannot be
the parent of a new asset; its existing parts keep pointing at it and can still be changed. Only
moving an asset under a retired parent is refused.

### History

`GET /api/v1/assets/{assetId}` includes `history`, oldest first:

```json
{ "kind": "STATUS_CHANGED", "fromStatus": "IN_SERVICE", "toStatus": "UNDER_REPAIR",
  "note": "Radiator leak", "actor": "…", "occurredAt": "2026-12-25T06:10:00Z" }
```

`kind` is `CREATED`, `UPDATED`, `STATUS_CHANGED` or `RETIRED`. `actor` is the membership that made
the change.

## Planned maintenance

Service schedules and their tasks (SOC-261) are on their own page: [maintenance](maintenance.md).
The asset history above still holds only status changes and notes; service visits are tasks.

## Not built yet

- **Depreciation postings.** The rate and the ledger account are recorded; nothing is posted.
- **Assets and warranties in the committee handover pack.** The register makes this possible; the
  pack does not read it yet.
- **Store inventory** (INV-04) and **asset gate passes** (INV-05), both parked.
- **Deactivating or renaming a category.**
