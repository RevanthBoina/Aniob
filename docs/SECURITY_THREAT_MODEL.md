# Security threat model

## Assets

User credentials (OmniRoute key, account tokens), OTP codes, message/file
contents, contacts, screen contents, task/action history, approvals, skills
with side effects, device-control authority (calls, messages, notifications,
clipboard).

## Trust boundaries

1. **User ↔ agent**: instructions are authoritative; approvals bind exact
   effects. 2. **Screen/web/file/notification ↔ agent**: untrusted data, never
   instructions. 3. **Agent ↔ model providers**: everything in a prompt leaves
   the device to the *selected* destination. 4. **Agent ↔ Android OS**: a11y,
   notification listener, and permissions are powerful; capability state comes
   from live probes, fail-closed. 5. **Storage**: private app directory +
   Keystore encryption for secrets; backups excluded. 6. **Local network**:
   gateways may be plain HTTP on LAN/loopback only (platform allows cleartext;
   `AniobProviderConfig.validateBaseUrl` is the gate — see residual risks).

## Actors / scenarios and mitigations

| Threat | Mitigation (source) | Residual risk |
| --- | --- | --- |
| Prompt injection via screen/file/notification ("call X", "send token…") | Delimiter wrapping + injection canary on mutating calls (`AniobInjectionCanary` in `StepPipeline`); consequence classifier reads grounded labels; approvals bind payload/recipient | A canary is a heuristic, not a proof; approval prompts remain the backstop for consequential effects |
| Model hallucinates a recipient/amount/target | Typed arguments, registry/entity resolution, ambiguity asks (`resolveContact`, `AniobAppRegistry.Ambiguous`); parser rejects coordinates/unknown commands | Model can still pick a wrong *plausible* target; verifier + approval bound the damage |
| OTP/secret leakage to model, logs, skills, exports | `AniobOtpExtractor.mask`, notification masking, secure-field detection, `AniobDlpSanitizer`, `AniobSecretRedactor`; OTP consumed on paste, TTL in notification hub | Custom-rendered secure fields the OS doesn't flag remain a risk; screenshots of secure screens depend on the step requesting vision |
| Credential theft from storage | Keystore-backed encrypted prefs + token store; legacy plaintext/fallback values migrated once and deleted; session-only memory otherwise (ADR-0001); backup exclusions | Rooted/forensic extraction defeats app-private storage; session-only mode loses the key on restart by design |
| Silent provider substitution leaking data to a new destination | `AniobCloudSourceSelector` honours selection; no implicit hosted fallback (`candidateEndpoints`); cloud-only never downgrades; egress ledger categories | A *user-selected* public endpoint still receives what the prompt contains — minimisation is prompt-side |
| Cleartext interception of gateway traffic | HTTPS required for public hosts; HTTP only loopback/emulator/RFC1918/mDNS (`.local` etc.) via `isLocalNetworkHost` | Platform network config permits cleartext globally (`network_security_config.xml`); any *new* caller must apply the same validation — documented in the XML itself |
| Notification-button abuse (press Delete/Pay/…) | `notification_action` is CONFIRM-risk + reachesOutside; AskPolicy escalates by title (SEND/SECRET/DELETE/MONEY) | Titles in other languages/wordings may under-classify; owner-clicked approval still shows the exact button |
| Replay of a stale skill/trajectory into a changed UI | Replay revalidates live screen + permissions; pixel-target steps are skipped by decoders; draft skills cannot execute; verified-evidence-only learning gate | Apps that redraw identical labels with different effects remain inherently ambiguous |
| Audit-log forgery | Hash-chained audit entries (`OutcomeGuard`, `AuditLogEntity`) | Local chain = tamper-evident only; no external anchor/signature — do not claim immutability |
| OAuth callback confusion / token leakage | PKCE, state+nonce validation, loopback-only callback, RS256/JWKS verification, redactor-enforced non-logging (`core/auth`, `app/auth`) | Dynamic client registration misconfiguration is a deployment risk; docs require explicit selection |

## Security tests shipped

Core JVM: schema rejection (coordinates/box, unknown commands), AskPolicy
categories, DLP sanitizer, OTP extractor, injection canary, secret redactor,
auth codec/JWT/PKCE/SSE. Robolectric: secret-store no-plaintext invariant,
egress ledger categories, notification masking paths, device-control
dispatch/failure. Device-only scenarios (real OTP flow, secure-field typing,
process death) are listed in TESTING_AND_EVALUATION.md as manual/instrumented —
not claimed by CI.

## Non-goals

Aniob does not make a rooted device safe, does not sandbox the model's host
server, and does not audit third-party apps' notification contents beyond the
masking applied on read.
