# Roadmap and known issues (evidence-labelled)

Labels: **Verified** = tests/device evidence named · **Implemented** = in
source, tests may be JVM-only · **Incomplete** = partial wiring Owner exists ·
**Blocked** = needs resource (device/SDK/secrets) · **Deferred** = deliberate.

| Area | Status | Evidence / next step |
| --- | --- | --- |
| Atomic recovery snapshots + terminal outcomes (PR #49) | Implemented, Unit-tested | `OutcomeStore`/`OutcomeGuard`, interrupted-task tests |
| Recovery-safe continuation (PR #50) | Implemented, Unit-tested | `AniobInterruptedTask`, end-to-end continuity tests |
| Task continuity + provider routing + trust (PR #51) | Implemented, Unit-tested | selector, egress ledger |
| Coordinate/box parser leak | **Fixed this campaign** | schema tests + burst tests (PR #52) |
| `notification_action` CONFIRM + title escalation | **Fixed this campaign** | AskPolicy/schema tests |
| Capability-manifest fail-closed defaults | **Fixed this campaign** | manifest tests; production already probes live |
| Secret-store weak fallback | **Fixed this campaign** (ADR-0001) | migration read-once; Robolectric no-plaintext test |
| Egress data categories | **Fixed this campaign** | ledger + provider wiring + test |
| Dead OpenAI-compat provider | **Deleted this campaign** | repo-wide caller grep = none |
| Structured planner expansion (UniversalPlanner domains beyond the 8) | Incomplete | Migrate domain-by-domain with parity tests; keep legacy rungs until proven (ARCHITECTURE.md) |
| Exported Room schemas 7–10 | Incomplete | Next Android build: commit generated 10.json; extend migration tests per version |
| Retention TTLs for histories/audit/skills | Incomplete | Stores are user-deletable; numeric retention + auto-prune only where implemented (event-log prune). Design decisions first (ADR) |
| Physical-device verification matrix | **Blocked** (no device in CI/sandbox) | Run TESTING_AND_EVALUATION scenarios; record in DEVICE_COMPATIBILITY.md |
| Instrumentation tests in CI | **Blocked** (no emulator job) | Proposed emulator job; until then androidTest is manual-only |
| Release signing in local sandbox | **Blocked** (secrets are CI-only by design) | release.yml path unchanged |
| PR #48 (structured capability plans branch, closed unmerged) | Deferred / superseded | Ideas re-evaluated against main; UniversalPlanner wiring above is the landed subset — do not cherry-pick blindly |

## Deferred explicitly

- New capability domains for the pattern planner (needs parity harness).
- Numeric retention windows and encrypted-at-rest Room (needs ADR + migration
  tests; current model = app-private storage + backup exclusion, stated in
  PRIVACY_DATA_FLOW.md).
- Any hosted-endpoint default. The hosted gateway stays opt-in only.
