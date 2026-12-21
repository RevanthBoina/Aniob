# Providers, routing and egress

## Selection truth (one owner per decision)

- **Which cloud**: the user's Settings choice via `AniobCloudSourceSelector`
  (`OMNIROUTE` default | `ACCOUNT`). An unavailable choice is
  `Unavailable(reason)` — never silently swapped to the other destination.
  Account choice requires signed-in state; gateway choice requires a configured
  keyless-or-keyed local/HTTPS endpoint.
- **Which endpoint**: `AniobProviderConfig.candidateEndpoints` — the user's
  address, plus the emulator alias only for blank/loopback defaults. The hosted
  `omniroute.online` is **not** an implicit fallback; it is used only when the
  user picks it.
- **Cloud vs local**: router mode (`cloud-only` never downgrades;
  `allowsLocalFallback`). A typed gateway failure may degrade a *step* to the
  on-device model in modes that allow it — the data destination change is a
  *reduction* in egress (cloud→device), never device→cloud.

## Implementations

| Path | Class | Egress recorded? |
| --- | --- | --- |
| OmniRoute gateway (chat, streaming vision, action steps, non-streaming steps) | `AniobOmniRouteProvider` | Yes — 4 record sites, with data categories |
| Signed-in account (Responses API) | `AniobAccountModelClient` | Yes — user prompt (+ screenshot when present); secret-redacted inputs |
| On-device engines (LiteRT-LM, llama.cpp) | `core/providers/*` | No network egress exists to record |
| Model downloads | model downloader (catalogue URLs, SHA-256 verified) | n/a |

Deleted in this campaign: `AniobOpenAICompatProvider`/`AniobOnDeviceProvider`
— zero production callers, no egress recording, raw response bodies in error
text. If an OpenAI-compatible *local server* path is wanted later, it must be
rebuilt behind the same interfaces with ledger recording and sanitized errors.

## Readiness vocabulary (do not conflate)

Configured (key/address present) ≠ Authenticated (account signed in / key
accepted) ≠ Endpoint reachable (TCP/health) ≠ Model list retrieved ≠ Inference
tested ≠ Selected ≠ Available for this operation (vision-capable model for a
screenshot step, etc.). `SystemState.cloudReady` follows the *selected* source
through the selector; auth/source changes refresh the snapshot without
inference calls.

## Failure behaviour

Every gateway response is classified by status **and** Content-Type before
parsing (`AniobGatewayClassifier`); HTML is never fed to the JSON parser or
echoed to the user. Failures are typed (`AniobGatewayException` +
`GatewayFailureKind`: 400/401/403/404/429/5xx/timeout/malformed), endpoints cool
down (`AniobGatewayHealth`), and a local gateway must accept TCP within 500 ms
before a request is built. A skipped endpoint is not counted as an LLM call.
Provider failure never re-routes sensitive content to an unselected endpoint,
and a plain-text error body never becomes a model action.

## Context construction

Prompts are assembled per step (system instructions stable; per-request screen
observation and ephemeral warnings kept out of committed history where the
assembler supports it). Compression preserves committed turns and
tool-call/result pairs (`PromptAssembler`, history budget). Screenshots attach
only when the step requests vision (`screenshotBase64`); action-step prompts
carry screen *text* by design — both are category-ledgered.

## Endpoint security

`validateBaseUrl`: HTTPS for public hosts; HTTP only for loopback, emulator
alias, RFC1918, RFC6598, link-local, IPv6 local, and `.local/.lan/.home/.internal`
names. The platform network config permits cleartext (OmniRoute's LAN listener
requires it) — application validation is the gate for the gateway path; see
SECURITY_THREAT_MODEL.md residual risks. Account transport disables redirects
(`followRedirects(false)`) and binds OAuth callbacks to IPv4 loopback.
