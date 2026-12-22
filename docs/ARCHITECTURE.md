# Architecture (as built)

Two Gradle modules. `:core-agent` is pure Kotlin/JVM (CI preflight enforces zero
`android.*` imports); `:app` is the Android platform boundary and depends on
`:core-agent`, never the reverse.

## Module map

| Area | Owner (core) | Android adapter (`:app`) |
| --- | --- | --- |
| Action vocabulary | `domain/AniobAction`, `domain/AniobActionSchema` (the one LLM JSON parser), `domain/DeviceCommand` (one device catalogue), `domain/SemanticTarget` | `device/AniobDeviceControl` (exhaustive `when`), `service/AniobAccessibilityService` |
| Step execution | `execution/StepPipeline` (shared gate: fresh capture → injection canary → re-ground → safety/AskPolicy → approval → dispatch → verify), `AniobActionExecutor`, `DeviceActionGateway`, `ActionBurstRunner` | ViewModel step loop calls the pipeline; no parallel executor exists |
| Grounding | `grounding/AniobGroundingResolver` (semantic targets → live pixels; fail-closed on miss) | accessibility tree capture |
| Routing/planning | `ladder/AniobExecutionRouter`, `AniobIntentResolver`, `AniobReflexResolver`, `AniobLaunchHub`, `capability/pattern/UniversalPlanner` + `CapabilityRegistry`, `intent/AniobTaskIntentClassifier` | `AniobExecutionRouter` wiring in ViewModel |
| Capability truth | `capability/AniobCapabilityManifest` (`DeviceState`, `blockedReason`) — defaults are fail-closed (unknown = unavailable) | `device/AniobCapabilityProbe.snapshot` (live probe, the only production constructor) |
| App inventory | `knowledge/AniobAppRegistry` (only source of truth; `AniobAppCatalog` is a facade) | `knowledge/AniobAppBootstrap` |
| Safety | `safety/AniobSafetyInterceptor` (hard stops), `safety/AskPolicy` (sole approval policy), `safety/AniobConsequenceClassifier`, `safety/AniobInjectionCanary`, `safety/AniobDlpSanitizer`, `safety/AniobOtpExtractor` | approval UI via `workflow/ApprovalController` |
| Verification/outcomes | `verifier/*`, `verification/*`, `domain/SuccessCriteria`, `outcome/*` (sealed outcomes; executor may emit actions, never evidence) | `db/OutcomeStore`, `db/OutcomeGuard` (SQL guard: VERIFIED requires an evidence reference) |
| Workflows | `workflow/WorkflowModels` (sealed actions/results/states), `WorkflowReducer`, `WorkflowRouter` | `workflow/WorkflowCoordinator`, `WorkflowActionHost`, `WorkflowRepository` |
| Persistence | contracts in core | Room `db/AniobDatabase` v10 (13 entities), DataStore (`aniob_setup`, `aniob_knowledge`, `workflow_destinations`), SharedPreferences (`aniob_prefs`, `aniob_models_pref`), encrypted prefs (`aniob_secrets`, Keystore) |
| Providers | `external/AniobActionStepProvider`, `auth/AniobCloudSourceSelector`, `providers/*` (local engines) | `provider/AniobOmniRouteProvider`, `auth/AniobAccountModelClient`, `provider/AniobProviderFactory`, egress ledger `provider/AniobEgressLedger` |
| Auth | `auth/*` (PKCE, JWT/JWKS, token client, SSE — all pure JVM; `AniobAuthRepository` is the only token owner) | `app/auth/*` (Keystore cipher, loopback callback, Custom Tab) |
| Memory/skills/learning | `memory/*`, `skills/AniobSkillEngine`, `skills/AniobSkillDistiller`, `tools/AniobReplayEngine` | `learning/AniobLearningPipelineImpl`, `db` knowledge base, Trust Center/Skills UI |

## Execution flow (one lifecycle)

```
chat/share intent → ViewModel submit
  → classifier/disposition (clarify vs act)
  → router: reflex shortcut | typed workflow | skill | model step
  → StepPipeline per action:
      fresh capture → injection canary → re-ground target on live screen
      → AskPolicy/interceptor (approval bound to exact action+payload)
      → executor (UI gesture via accessibility | DEVICE_CONTROL via
         AniobDeviceControl with capability pre-check)
      → re-observe → verifier vs SuccessCriteria → sealed outcome
  → OutcomeStore (atomic terminal persistence) → UI report → history
```

Bundled plans reuse the same gate per member (`ActionBurstRunner` re-captures
and re-grounds after every action; a member that no longer fits closes the plan
and continues single-step — it never fires blind and never fails the task for a
vanished target).

## Structured planning vs legacy routing (Phase 3 status)

`UniversalPlanner`/`CapabilityRegistry` (declarative verb+slot grammar, 8
capabilities) is wired in production in two places:
`AniobIntentResolver.capabilityPlan` (surfaces only plans the device layer can
honestly complete: install listing, torch sequences, single device commands,
intent URIs) and `AniobTaskIntentClassifier` (pattern-plan gate for
DEVICE_AUTOMATION disposition). App opening stays on the registry rung
(`AniobLaunchHub`) because it owns installed-package resolution and the launch
component; the planner still supplies postconditions. Migration rule: expand by
capability domain with plan/execute/verify tests; delete a legacy branch only
when its replacement proves parity — see `docs/ROADMAP.md`.

## Invariants that must not be reintroduced

- No second agent loop, executor, router, capability manifest, app registry,
  provider selector, approval controller, persistence layer, outcome store, or
  memory/skill store. Extend the owner; add a class only for a real, testable
  boundary.
- No coordinate/box target from a model (parser refuses both kinds); pixels come
  from the live tree only.
- A missing callback is not success; recovery data is cleared only after durable
  terminal persistence; irreversible effects are never auto-repeated on an
  unknown outcome.
