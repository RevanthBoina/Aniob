# Testing and evaluation

Evidence labels are mandatory in reports/PRs: **Source inspected**,
**Implemented**, **Unit-tested** (JVM), **Robolectric-tested** (app JVM tests),
**Emulator-tested**, **Physical-device-tested**, **Not verified**, **Blocked**.
A JVM test that mocks Android APIs is never described as device proof.

## Layers that exist today

| Layer | Where | Runs in CI? |
| --- | --- | --- |
| Core JVM unit tests | `core-agent/src/test` | Yes (`:core-agent:test`) |
| App Robolectric unit tests (`@Config(sdk=[33])`) | `app/src/test` | Yes (`:app:testDebugUnitTest`) |
| Android lint | `app/build.gradle.kts` (baseline committed) | Yes (`:app:lintDebug`) |
| Preflight guards | `scripts/ci-preflight.sh` (billing, sync, core purity, broad-catch ratchet, smoke pins, UX copy, catalog URLs, hygiene, locale/outcome guards) | Yes (first step) |
| Instrumentation (Compose UI, benchmark `TheTwenty`) | `app/src/androidTest` | **No** — needs emulator/device |
| Physical-device scenarios | manual QA checklist (`docs/QA_CHECKLIST.md`) | No |

## Coverage map (by risk)

- **Parsing/schema**: `DeviceControlSchemaTest`, `ActionBurstTest`,
  `AniobStructuredOutputTest`, `AniobLiteRtProviderTest` (coordinate rejection).
- **Grounding/burst**: `AniobGroundingResolverTest`, `BurstPlanScopeTest`,
  `BurstTargetGuard` tests in `ActionBurstTest`.
- **Safety/approval**: `AskPolicyTest`, `AniobSafetyInterceptorTest`,
  `AniobDlpSanitizerTest`, injection-canary and redactor tests, `Plan7TrustTest`.
- **Device commands**: `AniobReflexResolverTest` (CONFIRM never reflex),
  `DeviceEvidenceTest`, `AniobOtpAndSafetyTest`, `UniversalPatternTest`.
- **Continuity/recovery**: `ContinuousExecutionEndToEndTest` (restricted
  capability states, verified records, uncertain execution), interrupted-task
  tests, `OutcomeGuard` migration test.
- **Providers/auth**: gateway classifier/fallback tests (local HTTP server),
  provider config/registry tests, auth codec/JWT/PKCE/SSE tests,
  account-client tests.
- **Persistence/migrations**: `FeatureCombinationMigrationTest` (v6 snapshot →
  v10 chain, historical rows preserved). Gap: committed schemas stop at v6 —
  generate/commit v10 (see TASK_LIFECYCLE.md).
- **UI wiring (Robolectric)**: `AniobViewModelExecutionWiringTest`,
  `TrackerZeroCaptureTest` (tracker opens with zero captures/model calls),
  secret-store and egress-ledger tests.
- **Skills/memory/learning**: skill engine/codec/distiller tests, remember
  cache (coordinate-only targets do not replay), history-band scrubbing tests.

## Real-device matrix (manual; record per run)

Record for every device run: device/OEM, Android/API, app version + commit,
permissions granted, input, expected, actual, verification evidence, tier
(emulator vs physical). Priority scenarios: app launch foreground proof;
tap/long-press/input/swipe incl. secure fields; notifications + OTP lifecycle
(TTL, consume, clipboard sensitive flag); call/message-draft honesty; alarm/
calendar editor outcomes; file picker + file_read of PDF/docx extraction
limits; location share sheet; a11y disconnect/reconnect; process death before/
during/after dispatch; low-memory model load failure. Use synthetic contacts,
messages and files; never destructive tests on personal data.

## Metrics honesty

Benchmark/research harnesses (`docs/RESEARCH_BENCHMARK.md`, `TheTwenty`
instrumentation) validate the harness with fixtures; they are not device
performance claims. Report task-completion only with the verification tier and
device recorded; a model saying FINISH is not a metric.

## Reproducible defect reports

Include: app version + commit, device/Android, provider + model (never the
key), router mode, the exact instruction, expected vs actual, task ID from
history, and a redacted diagnostic export (user-initiated; credentials, OTPs,
full prompts and screenshots are excluded by the redactor). See
RELEASE_AND_RECOVERY.md.
