# Configuration reference

**What this is:** every setting the backend reads, with its environment variable, default and effect.
`backend/src/main/resources/application.yml` maps each environment variable to its property. Local
values go in the repository-root `.env` (see `.env.example`). Real environments set environment
variables, and secrets come from a secret manager.

**Rule:** a change that adds, renames or removes a setting updates this page, `application.yml` and
`.env.example` in the same PR (SOC-43, PLT-17).

## Database and migrations

| Environment variable | Property | Default | Effect |
|---|---|---|---|
| `SPRING_DATASOURCE_URL` | `spring.datasource.url` | `jdbc:postgresql://localhost:5432/societix` | Database the application connects to |
| `SPRING_DATASOURCE_USERNAME` | `spring.datasource.username` | `societix_app` | Runtime role: not a superuser, no `BYPASSRLS`, owns no tables. Migrations grant to it |
| `SPRING_DATASOURCE_PASSWORD` | `spring.datasource.password` | none, required | Runtime role password |
| `SPRING_FLYWAY_USER` | `spring.flyway.user` | `societix` | Schema owner role that runs migrations at startup |
| `SPRING_FLYWAY_PASSWORD` | `spring.flyway.password` | none, required | Owner role password |

## Security and identity

| Environment variable | Property | Default | Effect |
|---|---|---|---|
| `FIREBASE_PROJECT_ID` | `societix.security.firebase.project-id` | none, required | Firebase project whose ID tokens are accepted. Startup fails without it |
| `FIREBASE_JWK_SET_URI` | `societix.security.firebase.jwk-set-uri` | Google's securetoken JWK set | Keys used to verify ID tokens |
| `FIREBASE_AUTH_EMULATOR_HOST` | `societix.security.firebase.auth-emulator-host` | empty | Accept unsigned tokens from the Firebase Auth Emulator. Local only; requires Firebase Admin and a `demo-` project |
| `FIREBASE_ADMIN_ENABLED` | `societix.security.firebase.admin.enabled` | `false` | Start Firebase Admin, which sets membership claims. Without it membership changes answer `503` |
| `SOCIETIX_PHONE_ENCRYPTION_KEY` | `societix.security.phone-encryption-key` | empty | Base64 AES key for phone numbers at rest |
| `SOCIETIX_PLATFORM_ADMIN_BOOTSTRAP_FIREBASE_UID` | `societix.security.platform-admin.bootstrap.firebase-uid` | empty | When set, makes this Firebase user the first platform administrator at startup |
| `SOCIETIX_SOCIETY_CREATION_ENABLED` | `societix.security.society-creation-enabled` | `false` | Opens `POST /api/v1/societies` to platform administrators. Off: denied for everyone |
| `SOCIETIX_METRICS_ENABLED` | `societix.security.metrics-enabled` | `false` | Opens `/actuator/metrics` to platform administrators. Off: denied for everyone. Independent of society creation since SOC-43 |
| `SOCIETIX_ONBOARDING_REQUESTS_PER_IP_PER_MINUTE` | `societix.security.rate-limit.onboarding-requests-per-ip-per-minute` | `60` | Onboarding requests one IP may make per minute (Redis) |
| `SOCIETIX_MEMBERSHIP_REQUESTS_PER_USER_PER_HOUR` | `societix.security.rate-limit.membership-requests-per-user-per-hour` | `5` | Membership requests one user may make per hour (Redis) |

## Gate

| Environment variable | Property | Default | Effect |
|---|---|---|---|
| `SOCIETIX_GATE_PASSCODE_KEY` | `societix.gate.passcode-key` | empty | Base64 key of at least 32 bytes that protects worker gate passcodes. Without it, issuing a passcode and a passcode entry answer `503`. Changing it invalidates every passcode already issued. See [workers](../api/workers.md) |
| `SOCIETIX_GATE_PASSCODE_ATTEMPTS_PER_GUARD` | `societix.gate.passcode-attempts.per-guard` | `5` | Wrong worker passcodes one guard may enter in 15 minutes before passcode entry answers `429` (Redis) |
| `SOCIETIX_GATE_PASSCODE_ATTEMPTS_PER_DEVICE` | `societix.gate.passcode-attempts.per-device` | `10` | The same limit for one gate tablet |
| `SOCIETIX_GATE_PASSCODE_ATTEMPTS_PER_SOCIETY` | `societix.gate.passcode-attempts.per-society` | `50` | The same limit for a whole society, so many guards or tablets together cannot go further |

## Files

| Environment variable | Property | Default | Effect |
|---|---|---|---|
| `SOCIETIX_FILES_STORAGE` | `societix.files.storage` | `local` | Object storage adapter. `local` (disk) is the only one today |
| `SOCIETIX_FILES_SIGNING_KEY` | `societix.files.signing-key` | empty | Base64 key of at least 32 bytes that signs upload and download links. Without it uploads and downloads answer `503`. Changing it invalidates every link already issued |
| `SOCIETIX_FILES_PUBLIC_BASE_URL` | `societix.files.public-base-url` | `http://localhost:8080` | Address clients reach the backend at; the prefix of every file link |
| `SOCIETIX_FILES_LOCAL_ROOT` | `societix.files.local.root` | `<temp dir>/societix-files` | Folder the `local` adapter keeps file bytes in. Must be a durable, backed-up volume outside development |

See [private files](../api/files.md).

## Health and readiness

| Environment variable | Property | Default | Effect |
|---|---|---|---|
| `SOCIETIX_HEALTH_FIREBASE_ADMIN_REQUIRED` | `societix.health.firebase-admin-required` | `true` | Readiness is `DOWN` while Firebase Admin is not running. Set `false` only where the environment deliberately runs without it |
| `SOCIETIX_HEALTH_OUTBOX_LAG_THRESHOLD` | `societix.health.outbox-lag-threshold` | `PT5M` | Readiness reports `DEGRADED` when the oldest due outbox event that is not parked is older than this ISO-8601 duration |

Endpoints (all public; details only for platform administrators):

| Endpoint | Includes | Answers |
|---|---|---|
| `/actuator/health/liveness` | Liveness state | `503` only when the application is broken and should be restarted |
| `/actuator/health/readiness` | Readiness state, database, Redis, migrations, Firebase Admin, notification providers, outbox lag | `503` when any of the first five is `DOWN`. `UNAVAILABLE` (a provider cannot send) and `DEGRADED` (outbox behind) answer `200` and keep the instance in traffic |
| `/actuator/health` and `/health` | Everything | `UP` unless something is `DOWN`; `UNAVAILABLE` and `DEGRADED` do not change it |

Use the liveness and readiness paths for platform probes.

## Gate

| Environment variable | Property | Default | Effect |
|---|---|---|---|
| `SOCIETIX_GATE_PURGE_ON_STARTUP` | `societix.gate.purge-on-startup` | `true` | Deletes expired visitor names before the web server starts, so a restored database never serves them. See [gate retention](../api/gate.md#purge-runs-backups-and-restore) |

## Notifications

| Environment variable | Property | Default | Effect |
|---|---|---|---|
| `SOCIETIX_WHATSAPP_ENABLED` | `societix.notifications.whatsapp.enabled` | `false` | Send WhatsApp through Meta's Cloud API. Off: a fail-closed stub, shown as `UNAVAILABLE` in readiness |
| `SOCIETIX_WHATSAPP_GRAPH_API_VERSION` | `societix.notifications.whatsapp.graph-api-version` | empty | Graph API version in request paths |
| `SOCIETIX_WHATSAPP_PHONE_NUMBER_ID` | `societix.notifications.whatsapp.phone-number-id` | empty | Sending phone number ID |
| `SOCIETIX_WHATSAPP_ACCESS_TOKEN` | `societix.notifications.whatsapp.access-token` | empty | Cloud API token. Secret |
| `SOCIETIX_WHATSAPP_TEMPLATE_NAME` | `societix.notifications.whatsapp.template-name` | empty | Approved message template |
| `SOCIETIX_WHATSAPP_TEMPLATE_LANGUAGE` | `societix.notifications.whatsapp.template-language` | `en_US` | Template language |
| `SOCIETIX_WHATSAPP_WEBHOOK_VERIFY_TOKEN` | `societix.notifications.whatsapp.webhook.verify-token` | empty | Token for Meta's webhook setup challenge. Secret |
| `SOCIETIX_WHATSAPP_WEBHOOK_APP_SECRET` | `societix.notifications.whatsapp.webhook.app-secret` | empty | App secret that verifies `X-Hub-Signature-256`. Secret |
| `SOCIETIX_TWILIO_ENABLED` | `societix.notifications.twilio.enabled` | `false` | Enable Twilio SMS or WhatsApp for the configured senders. |
| `SOCIETIX_TWILIO_TEST_CREDENTIALS` | `societix.notifications.twilio.test-credentials` | `false` | Simulate SMS with Twilio test credentials and sender `+15005550006`. |
| `SOCIETIX_TWILIO_ACCOUNT_SID` | `societix.notifications.twilio.account-sid` | `empty` | Twilio Account SID for the chosen credential mode. |
| `SOCIETIX_TWILIO_AUTH_TOKEN` | `societix.notifications.twilio.auth-token` | `empty` | Twilio Auth Token. Inject as a secret. |
| `SOCIETIX_TWILIO_SMS_FROM` | `societix.notifications.twilio.sms-from` | `empty` | E.164 SMS sender. An empty value leaves SMS unavailable. |
| `SOCIETIX_TWILIO_WHATSAPP_FROM` | `societix.notifications.twilio.whatsapp-from` | `empty` | E.164 WhatsApp sender. An empty value preserves the existing Meta provider. |
| `SOCIETIX_TWILIO_WHATSAPP_CONTENT_SID` | `societix.notifications.twilio.whatsapp-content-sid` | `empty` | Approved Content SID required for registered WhatsApp senders. |
| `SOCIETIX_TWILIO_WHATSAPP_SANDBOX` | `societix.notifications.twilio.whatsapp-sandbox` | `false` | Permit free-form messaging through the Twilio Sandbox sender `+14155238886`. |
| `SOCIETIX_TWILIO_PUBLIC_BASE_URL` | `societix.notifications.twilio.public-base-url` | `empty` | Public HTTPS origin used for live delivery callbacks. |

SMS has no provider setting yet: the SMS channel is a fail-closed stub and readiness shows it as
`UNAVAILABLE`.

## Outbox and jobs

| Environment variable | Property | Default | Effect |
|---|---|---|---|
| none | `societix.outbox.poller.enabled` | `true` | Run the outbox poller. Tests turn it off to drive the processor by hand |
| `SOCIETIX_OUTBOX_POLL_DELAY_MS` | `societix.outbox.poll-delay-ms` | `3000` | Delay between outbox polls |
| `SOCIETIX_OUTBOX_BATCH_SIZE` | `societix.outbox.batch-size` | `100` | Events read per tenant per poll; must be positive |
| `SOCIETIX_JOBS_DAILY_CRON` | `societix.jobs.daily-cron` | `0 0 2 * * *` | When the daily due-work scheduler wakes |
| `SOCIETIX_JOBS_ZONE` | `societix.jobs.zone` | `UTC` | Zone the daily cron is read in |

## Copilot models

The full reference, with every per-use-case setting, is [`../api/copilot-models.md`](../api/copilot-models.md)
(SOC-181). The provider is Amazon Bedrock in India (Mumbai, with `in.` inference profiles that stay in
Mumbai and Hyderabad). The default model is Claude Haiku 5.5, pending the product owner's choice, with
OpenAI GPT-5.6 Luna as the first fallback.

| Environment variable | Property | Default | Effect |
|---|---|---|---|
| `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN` | none; read by the AWS SDK's default credentials chain | empty | AWS credentials. Secret. Prefer an IAM role or instance profile when deployed. Without credentials the copilot abstains and the application still starts |
| `SOCIETIX_COPILOT_MODELS_ALLOWED_CONTEXT_KINDS` | `societix.copilot.models.allowed-context-kinds` | `HELP` | Context guard: only these context kinds may be sent to a model |
| `SOCIETIX_COPILOT_MODELS_ALLOW_NON_INDIA_INFERENCE` | `societix.copilot.models.allow-non-india-inference` | `false` | Residency guard: `false` fails startup on a `global.`, `us.`, `eu.`, `apac.` (or other non-India) profile, a region outside `ap-south-1` / `ap-south-2`, or an endpoint override that is not Bedrock Runtime in the configured India region |
| `SOCIETIX_COPILOT_MODELS_REQUIRE_CREDENTIALS` | `societix.copilot.models.require-credentials` | `false` | `true` fails startup when no AWS credentials are found |
| `SOCIETIX_COPILOT_MODELS_MAX_IN_FLIGHT` | `societix.copilot.models.max-in-flight` | `64` | Generations running at once; more fail fast with `RATE_LIMITED` |
| `SOCIETIX_COPILOT_MODELS_CONNECT_TIMEOUT` | `societix.copilot.models.connect-timeout` | `PT2S` | Connect timeout to Bedrock |
| `SOCIETIX_COPILOT_ANSWERS_MODEL`, `SOCIETIX_COPILOT_DRAFTS_MODEL` | `societix.copilot.models.use-cases.<use>.model` | `in.anthropic.claude-haiku-5-5` | **The model setting** for Q&A answers and for drafts. Default pending the product owner's choice |
| `SOCIETIX_COPILOT_ANSWERS_FALLBACK_MODEL`, `SOCIETIX_COPILOT_DRAFTS_FALLBACK_MODEL` | `societix.copilot.models.use-cases.<use>.fallbacks[0].model` | `in.openai.gpt-5.6-luna` | First fallback model |
| `SOCIETIX_COPILOT_ANSWERS_REGION`, `SOCIETIX_COPILOT_DRAFTS_REGION` | `societix.copilot.models.use-cases.<use>.region` | `ap-south-1` | AWS Region called (`ap-south-2` is Hyderabad) |
| `SOCIETIX_COPILOT_ANSWERS_PROVIDER`, `SOCIETIX_COPILOT_DRAFTS_PROVIDER` | `societix.copilot.models.use-cases.<use>.provider` | `bedrock` | `bedrock`, or `none` to abstain |
| `SOCIETIX_COPILOT_ANSWERS_ENDPOINT`, `SOCIETIX_COPILOT_DRAFTS_ENDPOINT`, and the same with `_FALLBACK_` | `societix.copilot.models.use-cases.<use>.endpoint` | empty | Endpoint override. With `allow-non-india-inference: false`, only `https://bedrock-runtime.<region>.amazonaws.com` or a Bedrock Runtime VPC endpoint (`https://vpce-<id>.bedrock-runtime.<region>.vpce.amazonaws.com`) for the configured India region is accepted, anything else fails startup, and empty pins `https://bedrock-runtime.<region>.amazonaws.com`, so the AWS SDK's own endpoint settings (`AWS_ENDPOINT_URL`, `AWS_ENDPOINT_URL_BEDROCK_RUNTIME`, `aws.endpointUrl*` system properties, `endpoint_url` in an AWS profile) and `use_fips_endpoint` / `use_dualstack_endpoint` have no effect on the copilot. With `allow-non-india-inference: true`, empty leaves the endpoint to the AWS SDK, which honours those settings. No setting accepts plain http or a local server |
| `SOCIETIX_COPILOT_<USE>_DEADLINE`, `_TIMEOUT`, `_RETRIES`, `_BACKOFF`, `_BACKOFF_MAX`, `_MAX_OUTPUT_TOKENS`, `_TEMPERATURE`, `_CONCURRENCY`, `_ACQUIRE_WAIT`, and the same with `_FALLBACK_` | `societix.copilot.models.use-cases.<use>.*` | see the reference | Limits and fallbacks per use case |

## Copilot answers

`POST /api/v1/copilot/answers` (SOC-181, [`../api/copilot-answers.md`](../api/copilot-answers.md)). The
prefix is `societix.copilot.qa`, so these never collide with the `SOCIETIX_COPILOT_ANSWERS_*` model
settings above. Which context kinds may reach the model is `SOCIETIX_COPILOT_MODELS_ALLOWED_CONTEXT_KINDS`.

| Environment variable | Property | Default | Effect |
|---|---|---|---|
| `SOCIETIX_COPILOT_QA_DEADLINE` | `societix.copilot.qa.deadline` | `PT2.5S` | Most time one answer may take, measured in the server from the answer service's start to the built response; past it the caller gets the retrieved passages |
| `SOCIETIX_COPILOT_QA_RESPONSE_RESERVE` | `societix.copilot.qa.response-reserve` | `PT0.1S` | Time kept back from the model to build and record the response |
| `SOCIETIX_COPILOT_QA_MIN_MODEL_TIME` | `societix.copilot.qa.min-model-time` | `PT0.2S` | With less time left than this, the model is not called |
| `SOCIETIX_COPILOT_QA_RETRIEVAL_LIMIT` | `societix.copilot.qa.retrieval-limit` | `4` | Knowledge chunks retrieved per question (1 to 20) |
| `SOCIETIX_COPILOT_QA_MIN_SCORE` | `societix.copilot.qa.min-score` | `0.1` | Least similarity a chunk needs to be used; tuned to the local hashing embedder |
| `SOCIETIX_COPILOT_QA_REQUESTS_PER_USER_PER_MINUTE` | `societix.copilot.qa.requests-per-user-per-minute` | `20` | Questions per person per minute (Redis); more get `429` |

## Copilot conversations

`/api/v1/copilot/conversations` (SOC-181 part 3, [`../api/copilot-conversations.md`](../api/copilot-conversations.md)).
Each turn is answered by the `/answers` engine above, with its settings, and counts against the same
per-person limit.

| Environment variable | Property | Default | Effect |
|---|---|---|---|
| `SOCIETIX_COPILOT_ENCRYPTION_KEY` | `societix.security.copilot-encryption-key` | the phone key | Base64 32-byte AES key for what members type and the replies they see; without any key the routes answer `503` |
| `SOCIETIX_COPILOT_CONVERSATIONS_RETENTION` | `societix.copilot.conversations.retention` | `P30D` | A conversation, its messages and drafts are deleted this long after its last message (at most 90 days) |
| `SOCIETIX_COPILOT_CONVERSATIONS_PENDING_GRACE` | `societix.copilot.conversations.pending-grace` | `PT10S` | A turn not picked up by then is picked up by the sweep |
| `SOCIETIX_COPILOT_CONVERSATIONS_PROCESSING_LEASE` | `societix.copilot.conversations.processing-lease` | `PT30S` | How long a worker holds a turn before another may take it |
| `SOCIETIX_COPILOT_CONVERSATIONS_MAX_ATTEMPTS` | `societix.copilot.conversations.max-attempts` | `3` | Tries per turn before it is answered as unavailable |
| `SOCIETIX_COPILOT_CONVERSATIONS_MAX_CONCURRENT_TURNS` | `societix.copilot.conversations.max-concurrent-turns` | `32` | Turns answered at once on one instance; more wait for the sweep |
| `SOCIETIX_COPILOT_CONVERSATIONS_SWEEP_ENABLED` | `societix.copilot.conversations.sweep.enabled` | `true` | Runs the sweep that picks up turns whose hand-off was lost |
| `SOCIETIX_COPILOT_CONVERSATIONS_SWEEP_DELAY_MS` | `societix.copilot.conversations.sweep.delay-ms` | `5000` | Milliseconds between sweeps |

## Local services (docker compose only)

| Environment variable | Default | Effect |
|---|---|---|
| `REDIS_PORT` | `6379` | Host port for the Redis container |
| `PA_MOCK_PORT` | `1080` | Host port for the payment-aggregator sandbox |
