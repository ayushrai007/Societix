# SOC-7 — Machine-readable API contract (OpenAPI) and drift check

Merge state: **Open**, not merged. How it works and how to update it: [the contract page](../api/openapi.md).

## What was built

- `springdoc-openapi-starter-webmvc-api` 3.0.3 (the JSON document only, no Swagger UI) and
  `ApiContractConfiguration`: title, bearer scheme, stable operation names and the shared problem
  response.
- `GET /api/v1/openapi.json`, for signed-in callers only.
- `docs/api/openapi.json` (the contract, 254 operations) and `docs/api/endpoints.md` (the endpoint
  index), both generated.
- `docs/api/planned-endpoints.txt`: 50 endpoints that pages describe but that are not built.
- `OpenApiContractIT`: five checks, run by `./mvnw verify`.
- One CI step that summarises how the contract differs from the base branch.

## Choices made while building (not yet confirmed by the team)

| Question | Choice | Reason |
|---|---|---|
| springdoc or a hand-kept YAML | springdoc | A hand-kept file drifts, which is the problem this ticket exists to stop |
| Where the baseline lives | The committed `docs/api/openapi.json` | The pull request diff of that file is the "diff against master"; no network or second checkout is needed in CI |
| Who can read the served contract | Any signed-in caller; anonymous callers get 401 | The same document is in the repository, but nothing new is opened to the internet |
| Schema names | Full class names | With short names, 11 records were overwritten by another record of the same name |
| Operation names | `Controller_method` | The default adds a counter that changes for unrelated endpoints |
| Swagger UI | Not included | It adds a browser surface and third-party assets for no acceptance criterion |

## Acceptance criteria

All in `OpenApiContractIT`.

| Criterion | Test |
|---|---|
| The running app or the repo publishes an OpenAPI document that covers every shipped endpoint | `theContractIsServedToSignedInCallersOnly`, `everyVersionedEndpointIsInTheContract` |
| CI fails when an endpoint is added or changed without the contract changing | `theCommittedContractMatchesTheControllers` |
| The docs/api endpoint tables are generated from, or checked against, the contract | `theEndpointIndexIsGeneratedFromTheContract`, `anEndpointNamedInAnApiPageIsInTheContractOrListedAsPlanned` |

The ticket's mandatory idempotency test does not apply: this ticket adds one read-only endpoint and
no command.

## Known limits

- **The hand-written endpoint tables are checked, not generated.** Only `endpoints.md` is
  generated. The tables inside pages such as `billing.md` stay hand-written and are checked for
  endpoints that do not exist.
- **`201` shows as `200`** for endpoints that set the status in code. Fixing it means annotating
  about 40 controller methods, which is outside this ticket.
- **Error codes per endpoint are not listed**; one shared problem response is.
- **The CI summary step is untested.** It could not be run locally. It is informational: the build
  result does not depend on it.
- **One library was downloaded** to build this (`jackson-dataformat-yaml`, a dependency of
  springdoc). springdoc brings Jackson 2 alongside the application's Jackson 3; they do not
  conflict, but it is a second JSON library on the classpath.
- **Every open pull request that adds or changes an endpoint must regenerate the contract** after
  this merges, or its build fails. That is the point of the ticket, but it will be felt at once.
