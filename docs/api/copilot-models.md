# Copilot models

**What this is:** how the copilot calls a language model (SOC-181, part 1): the port, the configuration,
the data-residency guards and the metrics. The first endpoint on it is
[`POST /api/v1/copilot/answers`](copilot-answers.md) (SOC-181 part 2), which adds retrieval from the
knowledge index (SOC-180) and citations.

**Provider:** **Amazon Bedrock in India**, through the Converse API, called in Asia Pacific (Mumbai,
`ap-south-1`) with India geographic inference profiles (`in.` ids), which route requests only between
Mumbai and Hyderabad (`ap-south-2`). The product owner chose Bedrock in India because in-India processing
could not be confirmed for Gemini. The earlier Gemini adapter is kept, unmerged, on branch
`fm/soc-181-gemini-adapter`.

**Models (default pending the product owner's choice):**

| Role | Model | Bedrock id | Price read on 2026-12-25, per million tokens (in / out) |
|---|---|---|---|
| Default | Anthropic Claude Haiku 5.5 | `in.anthropic.claude-haiku-5-5` | $0.11 / $0.55 for prompts up to 100K tokens (not found on an AWS page that could be read; see [Status](#status-checked-2026-12-25)) |
| First fallback | OpenAI GPT-5.6 Luna | `in.openai.gpt-5.6-luna` | $0.22 / $1.32 (geo cross-Region, commercial Regions, on the AWS model card) |

The product owner has not yet chosen which of the two is the default. Haiku 5.5 is the default for now
because it is the cheaper of the two at the prices read; swapping them is two environment variables
(see [Swapping the model](#swapping-the-model)). Both are configuration, not code: every use case can
name another Bedrock model.

## The port

Copilot code calls `com.societix.copilot.domain.TextGenerator` and nothing else (dd-04 section 8). The AWS
SDK and the model ids appear only in the adapter and its configuration in `com.societix.copilot.internal`.

```java
CompletableFuture<GenerationOutcome> generate(GenerationRequest request);

GenerationRequest(useCase, systemPrompt, contextChunks, userText, maxOutputTokens, deadline)
GenerationContextChunk(kind, sourceId, text)          // kind: HELP, LEDGER, BYLAW, NOTICE, MOM, QUOTE
GenerationResult(text, tokensIn, tokensOut, latency, provider, model)
GenerationFailure(reason, detail)                     // detail never holds prompt or response text
```

The future always completes normally, by the use case's deadline at the latest. It never hangs and never
completes exceptionally. An unknown use case throws `IllegalArgumentException` at once; that is a
programming error. `maxOutputTokens` in a request can lower the configured cap, never raise it, and
`deadline` (optional) can shorten the use case's deadline for that request, never lengthen it; the answer
endpoint passes what is left of its own 2.5-second budget.
`tokensIn` and `tokensOut` are Converse's `usage.inputTokens` and `usage.outputTokens`. `latency` counts
from the call, so it includes retries and fallbacks.

| Failure reason | When | `tryAgainLater()` | The caller should |
|---|---|---|---|
| `TIMEOUT` | No model answered before its timeout or the use case deadline (`ModelTimeoutException`, an SDK call timeout) | `true` | Say "try again later" |
| `RATE_LIMITED` | `ThrottlingException`, `ServiceQuotaExceededException`, or the model's local concurrency limit (or `max-in-flight`) was full | `true` | Say "try again later" |
| `UNAVAILABLE` | 5xx (`InternalServerException`, `ServiceUnavailableException`), a network error, `AccessDeniedException`, `ResourceNotFoundException`, `ModelErrorException` | `true` | Say "try again later" |
| `REFUSED_BY_GUARD` | The request held context the context guard does not allow | `false` | Abstain with the "ask the committee" handoff |
| `BAD_RESPONSE` | `ValidationException`, or an answer that was blocked by a guardrail or content filter, or empty | `false` | Abstain |
| `DISABLED` | Provider `none`, or no AWS credentials found | `false` | Abstain |

When every model fails, the last real failure is returned; a disabled fallback never hides why the
models before it failed. A failure's `detail` names the Bedrock error type, never the provider's error
message, which can echo the prompt.

## How a request runs

1. **Context guard.** Every context chunk's kind must be in `allowed-context-kinds`. If not, the request
   ends with `REFUSED_BY_GUARD` before any thread or network call.
2. **Off the request thread.** The work runs on a virtual thread. At most `max-in-flight` generations run
   at once; one more fails fast with `RATE_LIMITED` instead of queueing.
3. **Models in order.** The use case's model is tried first, then each fallback in order, all inside the
   use case's `deadline`.
4. **Concurrency limit.** Each provider, region and model has one semaphore, shared by every use case
   that names it and sized by the smallest `concurrency` configured for it. A call waits up to
   `acquire-wait` for a permit (`PT0S` fails fast); without one it moves on to the next model.
5. **Retries.** Only timeouts (`ModelTimeoutException`, SDK timeouts, 408), throttling
   (`ThrottlingException`, 429, `ModelNotReadyException`) and 5xx are retried on the same model, `retries`
   times. The pause before each retry is the local backoff, which starts at `backoff`, doubles and is capped
   at `backoff-max`, or the provider's own retry hint when that is longer: `backoff-max` caps only the local
   backoff, and the provider's delay is a minimum that is never shortened. The adapter reads the hint from
   the error response's `Retry-After` header (delta-seconds or an HTTP-date) and `x-amz-retry-after`
   (milliseconds, as the AWS SDK reads it), taking the longer; with neither, it is zero. If the pause and a
   minimal attempt (100 ms) do not fit in the time left before the deadline, that model is not retried: the
   router moves on to the next model at once, or, with none left, returns the failure at once instead of
   sleeping into the deadline. `ValidationException`, `AccessDeniedException`, `ResourceNotFoundException`
   and `ServiceQuotaExceededException` are not retried; they move on to the next model. The SDK's own
   retries are off (`AwsRetryStrategy.doNotRetry()`), so the router decides alone.
6. **Deadline.** Each attempt's SDK call timeout is the smaller of `timeout` and the time left. A safety net
   completes the future with `TIMEOUT` 100 ms after the deadline and cancels the attempt in flight.

**The adapter** (`BedrockModelClient`) uses the AWS SDK for Java v2 (`software.amazon.awssdk:bedrockruntime`,
version set by the AWS SDK BOM in `backend/pom.xml`), the async client on one shared Netty HTTP client
(connect, TLS and connection-acquire timeouts from `connect-timeout`, at most `max-in-flight` connections).
One SDK client is built per region and endpoint. The request is one `user` message: each context chunk as
a text block (`Source <KIND> <id>:` and its text), then the user's text; the system prompt goes in
`system`; `inferenceConfig` carries `maxTokens` and, only when set, `temperature`. Text blocks of the
answer are joined; reasoning blocks are dropped.

## Configuration

Properties live under `societix.copilot.models`. `application.yml` maps the environment variables below.

| Environment variable | Property | Default | Effect |
|---|---|---|---|
| `SOCIETIX_COPILOT_MODELS_ALLOWED_CONTEXT_KINDS` | `allowed-context-kinds` | `HELP` | Context kinds that may be sent to a model. See the guards below |
| `SOCIETIX_COPILOT_MODELS_ALLOW_NON_INDIA_INFERENCE` | `allow-non-india-inference` | `false` | `true` accepts model ids and regions that may process outside India. See the guards below |
| `SOCIETIX_COPILOT_MODELS_REQUIRE_CREDENTIALS` | `require-credentials` | `false` | `true` fails startup when no AWS credentials are found; `false` lets every model abstain |
| `SOCIETIX_COPILOT_MODELS_MAX_IN_FLIGHT` | `max-in-flight` | `64` | Generations running at once across all use cases |
| `SOCIETIX_COPILOT_MODELS_CONNECT_TIMEOUT` | `connect-timeout` | `PT2S` | TCP connect, TLS and connection-acquire timeout |
| `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN` | none | empty | AWS credentials, read by the SDK's default chain. Secret. Prefer an IAM role in deployed environments |

Per use case, under `use-cases.<name>` (`answers` and `drafts` are defined). `<USE>` is `ANSWERS` or
`DRAFTS` in the variable names.

| Property | Variable | `answers` | `drafts` | Effect |
|---|---|---|---|---|
| `deadline` | `SOCIETIX_COPILOT_<USE>_DEADLINE` | `PT8S` | `PT20S` | Whole request, retries and fallbacks included |
| `provider` | `SOCIETIX_COPILOT_<USE>_PROVIDER` | `bedrock` | `bedrock` | `bedrock` or `none` (always abstains) |
| **`model`** | **`SOCIETIX_COPILOT_<USE>_MODEL`** | **`in.anthropic.claude-haiku-5-5`** | same | **The model setting.** A Bedrock model id or inference profile id. Default pending the product owner's choice |
| `region` | `SOCIETIX_COPILOT_<USE>_REGION` | `ap-south-1` | `ap-south-1` | AWS Region the SDK calls and signs for |
| `endpoint` | `SOCIETIX_COPILOT_<USE>_ENDPOINT` | empty | empty | Endpoint override. With `allow-non-india-inference: false`, only the Bedrock Runtime endpoint of `region` in India or a Bedrock Runtime VPC endpoint there is accepted, and empty pins the Regional endpoint of `region`. With it `true`, empty leaves the endpoint to the AWS SDK. See [Endpoint guard](#endpoint-guard-startup) |
| `timeout` | `SOCIETIX_COPILOT_<USE>_TIMEOUT` | `PT4S` | `PT10S` | One attempt |
| `retries` | `SOCIETIX_COPILOT_<USE>_RETRIES` | `1` | `1` | Extra attempts on timeout, throttling or 5xx (0 to 5) |
| `backoff`, `backoff-max` | `SOCIETIX_COPILOT_<USE>_BACKOFF`, `_BACKOFF_MAX` | `PT0.2S`, `PT1S` | `PT0.5S`, `PT2S` | Local retry pause: doubles from the first up to the second. A longer `Retry-After` from the provider is waited out in full, or the retry is skipped if it cannot fit in the deadline |
| `max-output-tokens` | `SOCIETIX_COPILOT_<USE>_MAX_OUTPUT_TOKENS` | `1024` | `2048` | Output cap (`inferenceConfig.maxTokens`) |
| `temperature` | `SOCIETIX_COPILOT_<USE>_TEMPERATURE` | empty | empty | 0 to 1, sent only when set. Empty sends none, so the model's default applies; neither model card documents temperature, so leave it empty unless the model is known to accept it |
| `concurrency` | `SOCIETIX_COPILOT_<USE>_CONCURRENCY` | `16` | `4` | Calls at once to this provider, region and model |
| `acquire-wait` | `SOCIETIX_COPILOT_<USE>_ACQUIRE_WAIT` | `PT0.25S` | `PT1S` | Wait for a concurrency permit; `PT0S` fails fast |
| **`fallbacks[0].model`** | **`SOCIETIX_COPILOT_<USE>_FALLBACK_MODEL`** | **`in.openai.gpt-5.6-luna`** | same | **The first fallback model** |
| `fallbacks[0].*` | `SOCIETIX_COPILOT_<USE>_FALLBACK_PROVIDER`, `_REGION`, `_ENDPOINT`, `_TIMEOUT`, `_RETRIES`, `_MAX_OUTPUT_TOKENS`, `_TEMPERATURE`, `_CONCURRENCY`, `_ACQUIRE_WAIT` | retries `0`, concurrency `4`; the rest as the model above | retries `0`, concurrency `2`; the rest as the model above | Each unset variable takes the use case's value (temperature excepted: empty unless set). `provider: none` switches the fallback off. More fallbacks can be added as `fallbacks[1]` and so on; unset fields are inherited from the use case |

Settings that could never work (an unknown provider, a model id with `/`, a region that is not an AWS
Region name, a non-https endpoint, an endpoint with user info, a path, a query or a fragment, an AWS
endpoint in another region than `region`, a temperature outside 0 to 1, a zero timeout) fail startup with
the property named.

**Credentials** come only from the AWS SDK's default credentials provider chain: environment variables
(`AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN`), web identity, the shared AWS files,
the container role, then the EC2 instance profile. They are never a property in `application.yml`, never
in `.env.example` with a value, and never logged; only whether the chain found any is. Without credentials,
and with `require-credentials: false`, each Bedrock model abstains with `DISABLED`, with one warning, and
the chain is looked at again at most every 30 seconds. The IAM principal needs `bedrock:InvokeModel` on the
inference profiles and on the models in both India Regions they route to, and the account must have access
to both models.

## Data-residency guards

There are two. Both are on by default.

### Model and region guard (startup)

**On by default:** `allow-non-india-inference: false`.

Startup fails, naming the use case and the setting, when a Bedrock model or fallback:

- has a region other than `ap-south-1` (Mumbai) or `ap-south-2` (Hyderabad);
- has a model id starting with `global.` (global cross-Region inference, which may process the request in
  any commercial AWS Region);
- has a model id for another geography's cross-Region profile, such as `us.`, `eu.`, `apac.`, `jp.`, `au.`
  or `us-gov.`.

India profiles (`in.`) and plain model ids are accepted in the two India Regions. Note that the AWS model
cards for both models say plain (in-Region) ids are **not** supported in Mumbai or Hyderabad on
`bedrock-runtime`; use the `in.` profiles. Setting `allow-non-india-inference: true` accepts any of the
above and logs a warning at startup for each such model. Do not set it in an environment that holds
residents' data without the data-protection owner's agreement.

### Endpoint guard (startup)

**On by default:** `allow-non-india-inference: false`.

An `endpoint` override receives the whole request: system prompt, context and the user's text. So while
`allow-non-india-inference` is `false`, startup fails, naming the use case, unless every override (the
fallbacks' included) is `https`, has no user info, path, query or fragment, has no port or port 443, and
its host is exactly one of these for the configured `region`, which must be `ap-south-1` or `ap-south-2`:

| Region | Regional endpoint | Interface VPC endpoint (AWS PrivateLink) |
|---|---|---|
| `ap-south-1` (Mumbai) | `bedrock-runtime.ap-south-1.amazonaws.com` | `vpce-<id>[-<suffix>][-ap-south-1<zone>].bedrock-runtime.ap-south-1.vpce.amazonaws.com` |
| `ap-south-2` (Hyderabad) | `bedrock-runtime.ap-south-2.amazonaws.com` | `vpce-<id>[-<suffix>][-ap-south-2<zone>].bedrock-runtime.ap-south-2.vpce.amazonaws.com` |

The Regional endpoints are the ones AWS lists for Bedrock Runtime in these Regions
([Amazon Bedrock endpoints and quotas](https://docs.aws.amazon.com/general/latest/gr/bedrock.html)), which
list no FIPS or dual-stack Bedrock Runtime endpoint for either; FIPS hosts are therefore refused. The VPC
endpoint form is the one AWS documents for `--endpoint-url` when private DNS is off
([Bedrock interface VPC endpoints](https://docs.aws.amazon.com/bedrock/latest/userguide/vpc-interface-endpoints.html)).
With private DNS on, no override is needed: leave `endpoint` empty. Any other host (a proxy, a look-alike
such as `bedrock-runtime.ap-south-1.amazonaws.com.example`, another Region's Bedrock, another AWS service,
or the other India Region than `region`) fails startup before any network call.

**Empty `endpoint` is pinned, not left to the SDK.** The AWS SDK for Java resolves a client's endpoint
itself unless the client has an explicit `endpointOverride`, and that resolution reads settings the
application never sees: the system properties `aws.endpointUrlBedrockRuntime` and `aws.endpointUrl`, the
environment variables `AWS_ENDPOINT_URL_BEDROCK_RUNTIME` and `AWS_ENDPOINT_URL`, and, in the shared config
file's active profile, `bedrock_runtime.endpoint_url` (also in a `[services]` section) and `endpoint_url`
([Configure client endpoints](https://docs.aws.amazon.com/sdk-for-java/latest/developer-guide/endpoint-config.html);
in SDK 2.61.7, `AwsClientEndpointProvider` and the Bedrock Runtime client builder, which skip all of them
when the client has an override). So while `allow-non-india-inference` is `false`, every Bedrock client
gets an explicit override: the validated `endpoint` if set, otherwise
`https://bedrock-runtime.<region>.amazonaws.com` for the configured India `region`. The client also sets
its region explicitly (a profile's `region` or `AWS_REGION` does not apply) and switches FIPS and
dual-stack off, so `use_fips_endpoint`, `use_dualstack_endpoint`, `AWS_USE_FIPS_ENDPOINT` or
`aws.useFipsEndpoint` cannot fail it (the SDK refuses either with a custom endpoint, and Bedrock Runtime
has neither endpoint in India). Bedrock Runtime operations have no host prefix, so the host sent is
exactly the pinned one. A test (`ModelRouterTest.inIndiaOnlyModeABlankEndpointIsPinned…`) sets all of
these at once, pointing at the local fake, and checks that the signed request goes to the Mumbai endpoint;
an interceptor aborts it before transmission and the HTTP client is a counting stub, so nothing reaches
the network or the fake.

With `allow-non-india-inference: true`, any `https` host with no user info, path, query or fragment is
accepted, and an `amazonaws.com` host must still name `region`. An empty `endpoint` then sets no override:
the AWS SDK resolves the endpoint and **does** honour the SDK-level settings above, which can send the
request to any host. That mode is not for an environment that holds residents' data (see above).

No setting accepts plain `http` or a local server. The tests reach their local fake Converse server
(`FakeBedrock`) through a package-private factory, `ModelConfiguration.router(..., EndpointCheck)`, that
accepts exactly the fake's loopback address and passes every other value to the application's check; the
application always uses `ModelTarget.checkEndpoint`.

### Context guard (each request)

**On by default:** `allowed-context-kinds: HELP`.

Only `HELP` context, which Societix writes and which holds no tenant data, may be sent. A request with
any other kind of chunk (`LEDGER`, `BYLAW`, `NOTICE`, `MOM`, `QUOTE`) is refused with `REFUSED_BY_GUARD`
before any network call. With processing now in India the residency reason is weaker, but adding a
society-owned kind is still a decision for the data-protection owner, recorded in the PR that makes it.
Then set, for example, `SOCIETIX_COPILOT_MODELS_ALLOWED_CONTEXT_KINDS=HELP,LEDGER`. Kinds are listed,
never "all".

**What it does not cover.** The guard checks context chunks only. The user's own question (`userText`)
is not checked here: **[Decided 2026-12-26]** the answer service masks it for personal data before it
calls the router, and does not call it when masking fails
([copilot-answers.md](copilot-answers.md#personal-data-in-the-question)). Any other caller of the router
must do the same.

### Status (checked 2026-12-25)

- [Claude Haiku 5.5 model card](https://docs.aws.amazon.com/bedrock/latest/userguide/model-card-anthropic-claude-haiku-5-5.html):
  lists the geo inference id `in.anthropic.claude-haiku-5-5` under "Geo: India", with source
  `ap-south-1` or `ap-south-2` and destinations `ap-south-1` and `ap-south-2`; In-Region "No", Geo "Yes"
  in both; Converse "Yes" on `bedrock-runtime`. It gives no per-token price and points to the pricing page;
  prompts over 100,000 tokens are billed at higher "Long Context" rates.
- [AWS What's New, 15 December 2026](https://aws.amazon.com/about-aws/whats-new/2026/12/bedrock-claude-haiku-india-cris/):
  Claude Haiku 5.5 is offered in Mumbai and Hyderabad through India geographic cross-Region inference, and
  "inference requests are processed within India".
- [GPT-5.6 Luna model card](https://docs.aws.amazon.com/bedrock/latest/userguide/model-card-openai-gpt-56-luna.html):
  lists `in.openai.gpt-5.6-luna` under "Geo: India", with the same Mumbai and Hyderabad routing; In-Region
  not supported; Converse "Yes" on `bedrock-runtime`. Prices (Standard tier, commercial Regions, up to
  272K input tokens): Geo CRIS $0.22 input and $1.32 output per million tokens. It gives no India-specific
  price.
- [OpenAI models in India (AWS blog, 27 August 2026)](https://aws.amazon.com/blogs/machine-learning/introducing-openai-models-on-amazon-bedrock-for-in-country-inferencing-in-india/):
  names `in.openai.gpt-5.6-luna`; "Amazon Bedrock processes inference requests and data within India". It
  also says content flagged by abuse-detection classifiers is retained for offline abuse detection for
  some models, including GPT-5.6.
- [Amazon Bedrock pricing](https://aws.amazon.com/bedrock/pricing/): as read, no rows for Claude Haiku 5.5
  or GPT-5.6 Luna were found, so the Haiku 5.5 price of $0.11 / $0.55 is **not confirmed** on an AWS page.
  Recheck the page (or the AWS Pricing Calculator for Mumbai) before the product owner chooses.

## Metrics

Micrometer meters, visible at `/actuator/metrics` when `SOCIETIX_METRICS_ENABLED` is on. Tags are
configuration values and fixed names only; prompt and response text never reach a meter or a log line,
and the request, chunk and result types leave their text out of `toString()`.

| Meter | Type | Tags | What |
|---|---|---|---|
| `societix.copilot.generation` | Timer | `use_case`, `provider`, `model`, `outcome` | Each request end to end. `provider` and `model` are the model that answered, or `none` |
| `societix.copilot.model.call` | Timer | `use_case`, `provider`, `model`, `outcome` | Each attempt at one model. `busy` means its concurrency limit was full |
| `societix.copilot.model.tokens` | Counter | `use_case`, `provider`, `model`, `direction` (`in`, `out`) | Tokens as Converse reports them |

`outcome` is `success` or a failure reason in lower case (`timeout`, `rate_limited`, `unavailable`,
`refused_by_guard`, `bad_response`, `disabled`). Keep the AWS SDK's `software.amazon.awssdk.request` and
Netty wire loggers below `DEBUG` in environments with real traffic.

## Swapping the model

- **Make Luna the default, Haiku the fallback:** `SOCIETIX_COPILOT_ANSWERS_MODEL=in.openai.gpt-5.6-luna`
  and `SOCIETIX_COPILOT_ANSWERS_FALLBACK_MODEL=in.anthropic.claude-haiku-5-5` (and the same for
  `_DRAFTS_`). When the product owner chooses, change the defaults in `application.yml` and this page.
- **Another Bedrock model:** set the model variable to its `in.` profile id. Check the model card for
  India availability, Converse support and whether it accepts `temperature`.
- **Call from Hyderabad:** `SOCIETIX_COPILOT_<USE>_REGION=ap-south-2`.
- **Turn the model off:** `SOCIETIX_COPILOT_<USE>_PROVIDER=none`. The copilot abstains.
- **Another provider:** implement `ModelClient` in `com.societix.copilot.internal` (one attempt, bounded
  by the timeout it is given, no logging of text, typed failures), add its name to `ModelTarget` and
  `ModelConfiguration`, and test it against a local fake server. Nothing outside the adapter changes. The
  Gemini adapter on branch `fm/soc-181-gemini-adapter` is an example.
