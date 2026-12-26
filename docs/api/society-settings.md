# Society settings (SOC-53)

Settings have a finite registry in code. The current value and its version are read through
`SocietySettings`. Business records can pin a version and resolve it again through
`atVersion(tenantId, key, version)`.

## Endpoints

| Method | Path | Authorization |
|---|---|---|
| GET | `/api/v1/society/settings` | Secretary, Treasurer, Auditor |
| PUT | `/api/v1/society/settings/{key}` | The key's designated write role |

Both endpoints derive the society from the verified request. Unknown keys and values outside the
schema or malformed request bodies return `400 SOC-400-VALIDATION`. A stale version returns `409 SOC-409-STALE-VERSION`.

Example: `PUT /api/v1/society/settings/billing.vacancy_policy`

```json
{"value":"CHARGE","expectedVersion":0}
```

The response includes the key, value, version, defaultValue, schema, writeRole, updatedBy (membership
ID) and updatedAt. GET returns all registered settings as `{items, nextCursor: null}`. The registry
is finite, so this collection is bounded.

## Initial registry

| Key | Default | Accepted values | Write role |
|---|---|---|---|
| billing.frequency | MONTHLY | MONTHLY | Treasurer |
| billing.invoice_day | 1 | Whole number, 1–31 | Treasurer |
| billing.due_day | 10 | Whole number, 1–31 | Treasurer |
| billing.start_on | null | ISO local date or null | Treasurer |
| billing.vacancy_policy | EXEMPT | EXEMPT, CHARGE | Treasurer |
| billing.note_approval_threshold_minor | 0 | Nonnegative integer paise | Treasurer |
| amenity.default_advance_days | null | Nonnegative integer days or null | Secretary |
| procurement.min_quotations | 3 | Whole number, 1–10 | Secretary |

The note threshold defaults to requiring approval for any positive note. A null start date leaves
billing unconfigured. SOC-101 will enforce the complete billing activation, scheduling, tax and
calendar rules. Before SOC-101 uses the note threshold as an approval boundary, establish independent
authorization for changes to that policy so the note maker cannot raise their own approval limit.
Gate retention is owned by SOC-120–122's `gate_policy.retention_days`. Its policy API and
retention job enforce the 30-day ceiling and monotonic shortening, including offline tablet sync.
Notification quiet hours are owned by SOC-33's `society.quiet_hours_start` and `quiet_hours_end`
settings and dispatch logic. Those domain-owned values have no duplicate editable keys in this
registry. SOC-240 owns the per-amenity policy; a null amenity default leaves the booking window
to that policy. A purchase request (SOC-115) needs `procurement.min_quotations` quotations that are
not rejected before it can be submitted; each submission records the value and its version
([procurement](procurement.md)).

## Version and audit semantics

An unchanged setting has virtual version 0 and no audit row. Registered defaults for version 0
are stable. Every actual change creates an immutable `society_setting` revision and a
`SOCIETY_SETTING_CHANGED` audit entry with the revision ID as its operation ID, in the same
transaction. The new revision has the next version, a timestamp and the acting membership ID.
The audit entry has resource type `society_setting` and the revision ID as its resource ID.
A repeat of the same update by the original actor returns the committed result; concurrent updates
based on the same version cannot both change it. Requests for an already-current value cause no
additional revision.

The database forces tenant row-level security, uses a tenant-qualified membership reference,
and rejects updates and deletes to the setting history. Triggers enforce contiguous revision
numbers and append the audit entry for every insert. The API serializes updates by key and
rechecks the acting member's role after obtaining that lock; role changes cannot invalidate an
in-flight authorization check before the revision commits. A later rule or default change must retain
the versions already used by dependent records.
