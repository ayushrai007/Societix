# The API contract (OpenAPI)

The versioned API (`/api/v1/**`) has a machine-readable contract in OpenAPI 3.1. Use it to generate
typed clients for the web and mobile apps, and to see exactly what an endpoint takes and returns.

| What | Where |
|---|---|
| The contract | [openapi.json](openapi.json) in this folder |
| The same document from a running application | `GET /api/v1/openapi.json` (JSON) and `GET /api/v1/openapi.json.yaml` (YAML), with a signed-in caller's token |
| Every endpoint in one list | [endpoints.md](endpoints.md), generated from the contract |
| Endpoints that pages describe but that are not built | [planned-endpoints.txt](planned-endpoints.txt) |

The contract is built from the controllers by springdoc, so it cannot describe an endpoint that does
not exist. There is no Swagger UI.

## What is checked on every build

`OpenApiContractIT` runs in `./mvnw verify`, and so in CI on every pull request.

| Check | What fails the build |
|---|---|
| The contract matches the code | `openapi.json` differs from what the controllers produce. An endpoint or a request or response shape cannot change unless the file changes in the same pull request |
| Every endpoint is covered | The application serves a path under `/api/v1/` that the contract leaves out, or a path outside `/api/v1/` that is not on the short list of deliberate exceptions |
| The index is current | `endpoints.md` differs from the contract |
| Pages do not invent endpoints | A page in `docs/api` names a `METHOD /api/v1/...` that is neither in the contract nor in `planned-endpoints.txt` |
| The planned list is honest | An endpoint in `planned-endpoints.txt` has been built and is still on the list |

Reviewers see a contract change as a diff of `openapi.json` in the pull request. CI also adds a
short summary of how the contract differs from the base branch.

## When you add or change an endpoint

1. Change the code.
2. Regenerate the two files:

   ```bash
   cd backend
   SOCIETIX_OPENAPI_WRITE=true ./mvnw verify -Dit.test=OpenApiContractIT -Dfailsafe.failIfNoSpecifiedTests=false
   ```

3. Commit `docs/api/openapi.json` and `docs/api/endpoints.md` with the code.
4. If you built an endpoint that was on `planned-endpoints.txt`, remove its line.
5. If a page describes an endpoint that is not built yet, add a line to `planned-endpoints.txt`.

## What is outside the contract

These are served outside `/api/v1/` on purpose and are not in the contract: `/health`,
`/webhooks/**` (provider callbacks), `/files/local/**` (local file storage in development) and
`/error`. Adding any other path outside `/api/v1/` fails the build until it is added to the list in
`OpenApiContractIT`.

## Limits of the contract

- **Success status codes.** An endpoint that answers `201 Created` through a `ResponseEntity` is
  shown as `200`. The contract cannot see the status set in code. The pages in this folder say which
  endpoints answer `201`.
- **Errors.** Every operation lists one `default` response: the problem body of
  [conventions](conventions.md) section 5. The contract does not list which error codes each
  endpoint can return.
- **Roles.** Who may call an endpoint is in [capabilities.md](capabilities.md), not in the contract.
- **Validation rules** written in code rather than as annotations (for example "a slot must end on
  the day it starts") are not in the contract.
- **Schema names** are full Java class names, such as
  `com.societix.assets.api.AssetController.NewAsset`. Short names would let two records with the
  same name in different modules overwrite each other.
- **The check covers endpoints the pages name as `METHOD /api/v1/...`.** A page that describes an
  endpoint in other words is not checked.
