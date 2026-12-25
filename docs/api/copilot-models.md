# Copilot models

**What this is:** how the copilot calls a language model (SOC-181, part 1): the port, the configuration,
the data-residency guard and the metrics. There is no HTTP endpoint yet; conversations and retrieval
build on this layer after the knowledge index (#82, SOC-180).

**Default model:** Google **Gemini 3.5 Flash-Lite** (`gemini-3.5-flash-lite`), chosen by the product owner
as the cheapest model that fits. It is a configuration default, not a code dependency: every use case can
name another model or provider without a code change.

## The port

Copilot code calls `com.societix.copilot.domain.TextGenerator` and nothing else (dd-04 section 8). No vendor
SDK or model name appears outside the adapter in `com.societix.copilot.internal`.

```java
CompletableFuture<GenerationOutcome> generate(GenerationRequest request);

GenerationRequest(useCase, systemPrompt, contextChunks, userText, maxOutputTokens)
GenerationContextChunk(kind, sourceId, text)          // kind: HELP, LEDGER, BYLAW, NOTICE, MOM, QUOTE
GenerationResult(text, tokensIn, tokensOut, latency, provider, model)
GenerationFailure(reason, detail)                     // detail never holds prompt or response text
```

The future always completes normally, by the use case's deadline at the latest. It never hangs and never
completes exceptionally. An unknown use case throws `IllegalArgumentException` at once; that is a
programming error. `maxOutputTokens` in a request can lower the configured cap, never raise it.
`tokensOut` includes thinking tokens, which are billed as output. `latency` counts from the call, so it
includes retries and fallbacks.

| Failure reason | When | `tryAgainLater()` | The caller should |
|---|---|---|---|
| `TIMEOUT` | No model answered before its timeout or the use case deadline | `true` | Say "try again later" |
| `RATE_LIMITED` | The provider answered 429, or the model's local concurrency limit (or `max-in-flight`) was full | `true` | Say "try again later" |
| `UNAVAILABLE` | 5xx, a network error, or 401, 403 or 404 (key, permission, region or model) | `true` | Say "try again later" |
| `REFUSED_BY_GUARD` | The request held context the data-residency guard does not allow | `false` | Abstain with the "ask the committee" handoff |
| `BAD_RESPONSE` | 400, or an answer that was blocked, empty or not JSON | `false` | Abstain |
| `DISABLED` | Provider `none`, or no API key | `false` | Abstain |

When every model fails, the last real failure is returned; a disabled fallback never hides why the
models before it failed.

## How a request runs

1. **Guard.** Every context chunk's kind must be in `allowed-context-kinds`. If not, the request ends with
   `REFUSED_BY_GUARD` before any thread or network call.
2. **Off the request thread.** The work runs on a virtual thread. At most `max-in-flight` generations run
   at once; one more fails fast with `RATE_LIMITED` instead of queueing.
3. **Models in order.** The use case's model is tried first, then each fallback in order, all inside the
   use case's `deadline`.
4. **Concurrency limit.** Each provider and model pair has one semaphore, shared by every use case that
   names the pair and sized by the smallest `concurrency` configured for it. A call waits up to
   `acquire-wait` for a permit (`PT0S` fails fast); without one it moves on to the next model.
5. **Retries.** Only timeouts, 408, 429 and 5xx are retried on the same model, `retries` times, with
   backoff that starts at `backoff`, doubles and stops at `backoff-max`. A provider's `Retry-After` counts
   up to that cap. A retry that would not fit in the remaining deadline is skipped.
6. **Deadline.** Each attempt's HTTP timeout is the smaller of `timeout` and the time left. A safety net
   completes the future with `TIMEOUT` 100 ms after the deadline and interrupts the attempt in flight.

## Configuration

Properties live under `societix.copilot.models`. `application.yml` maps the environment variables below.

| Environment variable | Property | Default | Effect |
|---|---|---|---|
| `SOCIETIX_COPILOT_MODELS_ALLOWED_CONTEXT_KINDS` | `allowed-context-kinds` | `HELP` | Context kinds that may be sent to a model. See the guard below |
| `SOCIETIX_COPILOT_MODELS_MAX_IN_FLIGHT` | `max-in-flight` | `64` | Generations running at once across all use cases |
| `SOCIETIX_COPILOT_MODELS_CONNECT_TIMEOUT` | `connect-timeout` | `PT2S` | TCP and TLS connect timeout |
| `SOCIETIX_COPILOT_GEMINI_API_KEY` | none (read by name, see below) | empty | Gemini API key. Without it the model abstains and the application still starts |

Per use case, under `use-cases.<name>` (`answers` and `drafts` are defined). `<USE>` is `ANSWERS` or
`DRAFTS` in the variable names.

| Property | Variable | `answers` | `drafts` | Effect |
|---|---|---|---|---|
| `deadline` | `SOCIETIX_COPILOT_<USE>_DEADLINE` | `PT8S` | `PT20S` | Whole request, retries and fallbacks included |
| `provider` | `SOCIETIX_COPILOT_<USE>_PROVIDER` | `gemini` | `gemini` | `gemini` or `none` (always abstains) |
| `model` | `SOCIETIX_COPILOT_<USE>_MODEL` | `gemini-3.5-flash-lite` | `gemini-3.5-flash-lite` | Model id in the URL |
| `endpoint` | `SOCIETIX_COPILOT_<USE>_ENDPOINT` | `https://generativelanguage.googleapis.com` | same | Base URL; https only. May hold `{region}` |
| `api-version` | `SOCIETIX_COPILOT_<USE>_API_VERSION` | `v1beta` | `v1beta` | Fills `{version}` |
| `path` | `SOCIETIX_COPILOT_<USE>_PATH` | `/{version}/models/{model}:generateContent` | same | Path template: `{version}`, `{model}`, `{region}`, `{project}` |
| `region` | `SOCIETIX_COPILOT_<USE>_REGION` | empty | empty | Fills `{region}`, for example `asia-south1` |
| `project` | `SOCIETIX_COPILOT_<USE>_PROJECT` | empty | empty | Fills `{project}` (Google Cloud project) |
| `api-key-variable` | none | `SOCIETIX_COPILOT_GEMINI_API_KEY` | same | Name of the environment variable that holds the key |
| `timeout` | `SOCIETIX_COPILOT_<USE>_TIMEOUT` | `PT4S` | `PT10S` | One attempt |
| `retries` | `SOCIETIX_COPILOT_<USE>_RETRIES` | `1` | `1` | Extra attempts on timeout, 429 or 5xx (0 to 5) |
| `backoff`, `backoff-max` | none | `PT0.2S`, `PT1S` | `PT0.5S`, `PT2S` | Retry pause: doubles from the first up to the second |
| `max-output-tokens` | `SOCIETIX_COPILOT_<USE>_MAX_OUTPUT_TOKENS` | `1024` | `2048` | Output cap (`generationConfig.maxOutputTokens`) |
| `thinking-level` | `SOCIETIX_COPILOT_<USE>_THINKING_LEVEL` | `minimal` | `low` | `minimal`, `low`, `medium`, `high`, or empty to send none |
| `concurrency` | `SOCIETIX_COPILOT_<USE>_CONCURRENCY` | `16` | `4` | Calls at once to this provider and model |
| `acquire-wait` | `SOCIETIX_COPILOT_<USE>_ACQUIRE_WAIT` | `PT0.25S` | `PT1S` | Wait for a concurrency permit; `PT0S` fails fast |
| `fallbacks[n].*` | `SOCIETIX_COPILOT_<USE>_FALLBACK_PROVIDER`, `_FALLBACK_MODEL`, `_FALLBACK_CONCURRENCY` (first fallback) | `gemini-3.5-flash`, concurrency `4`, retries `0` | `gemini-3.5-flash`, concurrency `2`, retries `0` | Ordered fallbacks. Each may set any field above except `deadline`; unset fields are inherited from the use case. `provider: none` switches one off |

Settings that could never work (an unknown provider, a model id with `/`, a non-https endpoint, a
placeholder with no value, a zero timeout) fail startup with the property named. A missing API key does
not: that model abstains, with one warning at startup that names the variable, never its value.

**The API key** is read only from the environment (or the local, git-ignored `.env`), by the variable name
in `api-key-variable`. It is never a property in `application.yml`, never part of the URL (it is sent in
the `x-goog-api-key` header), and never logged. A second key, for example for another Google project, is a
second variable named by a fallback's `api-key-variable`.

## Data-residency guard

**On by default:** `allowed-context-kinds: HELP`.

**Why.** Societix keeps residents' data in India ([`../03-tech-choices.md`](../03-tech-choices.md), DPDP).
The default endpoint, the Gemini API, does not promise where it processes a request, and Vertex AI's
`global` endpoint "may be processed in any Google Cloud location" with no residency guarantee. Until
in-India processing of the configured model is confirmed, only `HELP` context, which Societix writes and
which holds no tenant data, may be sent. A request with any other kind of chunk (`LEDGER`, `BYLAW`,
`NOTICE`, `MOM`, `QUOTE`) is refused with `REFUSED_BY_GUARD` before any network call.

**What it does not cover.** The guard checks context chunks only. The user's own question (`userText`)
is sent as written. For the HELP slice it is a how-to question, but a resident can type personal data
into it. Whether to redact or block such text before it leaves India is an open decision for SOC-181's
next part.

**How to change it.** Only after all of these:

1. The model is confirmed, on an official Google page, to serve and process requests in `asia-south1`
   (Mumbai) or another Indian region, and the endpoint is set to that regional endpoint (see below).
2. The data-protection owner agrees, and the change is recorded in the PR that makes it.
3. Then set, for example, `SOCIETIX_COPILOT_MODELS_ALLOWED_CONTEXT_KINDS=HELP,LEDGER`. Kinds are listed,
   never "all".

**Status (checked 2026-12-25).** No official Google page that could be read confirms that
`gemini-3.5-flash-lite` is served in `asia-south1` with data residency.
[Vertex AI data residency](https://docs.cloud.google.com/vertex-ai/generative-ai/docs/learn/data-residency)
lists the model and has an "India (asia-south1)" column, but says regional online ML processing outside
the US and EU requires Single Zone Provisioned Throughput, and the availability marks could not be read.
On [Vertex AI locations](https://docs.cloud.google.com/gemini/platform/resources/locations) the Asia
Pacific table, as read, lists Gemini 3.5 Flash, Gemini 3.1 Flash-Lite and Gemini 2.5 Flash-Lite but no
Gemini 3.5 Flash-Lite row. The [Gemini API model page](https://ai.google.dev/gemini-api/docs/models/gemini-3.5-flash-lite)
states no region. Recheck both Vertex pages in a browser before changing the guard.

## Metrics

Micrometer meters, visible at `/actuator/metrics` when `SOCIETIX_METRICS_ENABLED` is on. Tags are
configuration values and fixed names only; prompt and response text never reach a meter or a log line,
and the request, chunk and result types leave their text out of `toString()`.

| Meter | Type | Tags | What |
|---|---|---|---|
| `societix.copilot.generation` | Timer | `use_case`, `provider`, `model`, `outcome` | Each request end to end. `provider` and `model` are the model that answered, or `none` |
| `societix.copilot.model.call` | Timer | `use_case`, `provider`, `model`, `outcome` | Each attempt at one model. `busy` means its concurrency limit was full |
| `societix.copilot.model.tokens` | Counter | `use_case`, `provider`, `model`, `direction` (`in`, `out`) | Tokens; `out` includes thinking |

`outcome` is `success` or a failure reason in lower case (`timeout`, `rate_limited`, `unavailable`,
`refused_by_guard`, `bad_response`, `disabled`).

## Swapping the model or provider

- **Another Gemini model:** set `SOCIETIX_COPILOT_ANSWERS_MODEL` (and `_DRAFTS_`). Check that the model
  accepts the configured `thinking-level`; set it empty for a model without thinking.
- **Turn the model off:** `SOCIETIX_COPILOT_ANSWERS_PROVIDER=none`. The copilot abstains.
- **Vertex AI with an API key (express mode, global):** endpoint `https://aiplatform.googleapis.com`,
  api-version `v1`, path `/{version}/publishers/google/models/{model}:generateContent`. The global endpoint
  gives no residency guarantee, so keep the guard as it is. Not yet tried against the live API.
- **Vertex AI regional (for example Mumbai):** endpoint `https://{region}-aiplatform.googleapis.com`,
  region `asia-south1`, project set, path
  `/{version}/projects/{project}/locations/{region}/publishers/google/models/{model}:generateContent`.
  Regional Vertex endpoints normally authenticate with a service account's OAuth token, which this adapter
  does not send yet; adding it is the work that would come with confirmed in-India serving.
- **Another provider:** implement `ModelClient` in `com.societix.copilot.internal` (one attempt, bounded
  by the timeout it is given, no logging of text, typed failures), add its name to `ModelTarget` and
  `ModelConfiguration.client`, and test it against a local fake server. Nothing outside the adapter
  changes.
