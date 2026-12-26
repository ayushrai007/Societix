# Copilot queries (SOC-182)

The copilot reads society data only through fixed query templates. It never writes SQL and it
can't change data. A template is a SELECT over a `copilot_view_` view, run in its own read-only
transaction under the runtime role, so forced row-level security limits it to the request's society.

The templates are the allow-list. Each one answers from a report in the
[report catalogue](reports.md) and keeps that report's roles.

## Endpoints

| Method and path | Who | Result |
|---|---|---|
| `GET /api/v1/copilot/query-templates` | Any member of the request's society | `{items}`: the templates the caller's roles may run, each with `name`, `description`, `parameters` (`name`, `type` `DATE` or `CHOICE`, `required`, `choices`) and `columns`. A member with none of the roles gets an empty list. |
| `POST /api/v1/copilot/queries` | The template's roles | `{template, columns, rows, truncated}`. Each row is an object keyed by the column names. Amounts are whole paise. At most 500 rows come back; `truncated` is `true` when there were more. |

Platform administrators can't call either endpoint: there is no society to answer from.

Request body:

```json
{"template": "ACCOUNT_TOTALS", "parameters": {"from": "2026-04-01", "to": "2027-03-31"}}
```

Only `template` and `parameters` may be given. Every parameter value is a string that must parse as
its type: a `DATE` is exactly `YYYY-MM-DD`, a `CHOICE` is one of its listed values. The value is then
bound as a query parameter, never written into the SQL.

## Templates

All three are society totals with no personal data (personal-data class `none`). They are open to
`TREASURER`, `SECRETARY` and `AUDITOR`, as the financial statements are.

| Template | Parameters | Columns |
|---|---|---|
| `ACCOUNT_TOTALS` | `from`, `to` | `accountCode`, `accountName`, `accountType`, `debitMinor`, `creditMinor` |
| `MONTHLY_INCOME_AND_EXPENSE` | `from`, `to` | `month` (`YYYY-MM`), `incomeMinor`, `expenseMinor` |
| `ACCOUNT_BALANCES_AS_OF` | `asOf`, optional `accountType` (`ASSET`, `LIABILITY`, `EQUITY`, `INCOME`, `EXPENSE`) | `accountCode`, `accountName`, `accountType`, `isFund`, `balanceMinor` |

`balanceMinor` is positive on an account's normal side: debit for assets and expenses, credit for
the rest.

## Refusals

A refused request answers `400 SOC-400-VALIDATION-COPILOT-QUERY`, or `403` for a role that may not
run the template. The detail names the reason and never repeats the request.

| Reason | When |
|---|---|
| `MALFORMED_REQUEST` | The body, or `parameters`, is not a JSON object |
| `UNKNOWN_FIELD` | The body has another field, such as `sql` |
| `UNKNOWN_TEMPLATE` | No template has exactly this name |
| `UNKNOWN_PARAMETER` | A parameter the template does not take |
| `MISSING_PARAMETER` | A required parameter is absent |
| `INVALID_PARAMETER` | A value is not of its type, or `from` is after `to` |
| `ROLE_NOT_ALLOWED` | None of the caller's roles may run the template (`403`) |

## What is logged

Every query, answered or refused, adds a row to `copilot_query_log`: the caller, the template when
its name is known, the outcome, the refusal reason or the row count, and the SHA-256 and length of
the request body. The body itself is never stored. A refused body may hold an injection attempt or a
member's personal data, and the hash is enough to match a log row to a request someone reports.
A template run for a [copilot answer](copilot-answers.md#the-25-second-deadline-what-is-measured) has
`statement_timeout` set to what is left of that answer's deadline, and so does its log row; a query the
server cancels at that point is neither answered nor refused and adds no row (the answer's access-log
row records the question). If the query read its rows but its log row could not be written in time,
the row is not written and the answer shows none of the query's rows. This endpoint itself sets no
statement timeout.

The runtime role can only add log rows. It can't read, change or delete them.

## What the database guarantees

- Each `copilot_view_` view is `security_invoker`, so it runs with the caller's rights and the
  ledger tables' forced row-level security applies.
- The runtime role has only SELECT on the views and only INSERT on the log.
- A query runs only when PostgreSQL reports its transaction as read-only. Called from inside a
  writable transaction, it starts a new read-only one.

## Not yet covered

- Residents. A template that returns one unit's figures needs the caller's unit scope from SOC-19
  (#57, not merged), so none is listed yet.
- The model side. SOC-181 part 2 ([copilot answers](copilot-answers.md)) picks at most one template
  from a question by fixed word rules and runs it through this layer, so each such run is validated
  and logged here like any other; every question also writes a `COPILOT_QUERY` row to the
  [access log](access-log.md).
