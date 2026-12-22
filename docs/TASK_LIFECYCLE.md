# Task lifecycle, recovery and outcomes

Source-verified against `execution/StepPipeline.kt`, `run/AniobInterruptedTask.kt`,
`run/TaskInputChannel.kt`, `db/ActiveTaskEntity.kt`, `db/OutcomeStore.kt`,
`db/OutcomeGuard.kt`, and the PR #49–#51 implementations merged into main
(915b18c).

## Input types are distinct

User instructions, queued next-tasks, clarifications/Grill-Me answers,
confirmations/rejections, steering corrections, and cancellations are different
inputs (`TaskInputKind`). Steering preserves verified progress and evidence;
a new queued task never silently rewrites the running one. A stale clarification
answer (generation mismatch) is not applied to a newer question.

## Lifecycle

OBSERVE → UNDERSTAND → PLAN → CLARIFY → AUTHORISE → EXECUTE → SETTLE →
RE-OBSERVE → VERIFY → RECORD → REPORT → (LEARN only from verified evidence).

- Observation always captures fresh state; a failed capture fails the step —
  stale planning data is never reused as current.
- Targets are re-grounded against the live observation; a recycled SoM index
  naming a different widget is a grounding miss, not a dispatch.
- Approval is re-evaluated on the final healed action so it covers exactly what
  dispatches. Approvals bind to task/action/generation/destination/payload
  (`workflow/ApprovalFingerprint.kt`); any change invalidates them.
- Cancellation is honoured at step boundaries and during waits. If an effect
  already dispatched, the report says so — cancellation never claims rollback.

## Outcomes are sealed and honest

Terminal outcomes distinguish verified, unverified, partial, failed, cancelled,
interrupted and unknown. `OutcomeGuard` enforces at SQL level that a VERIFIED
outcome carries an evidence reference; the executor can emit actions but never
evidence origins. `completesOnDispatch` device commands may close on dispatch
only where dispatch *is* the outcome (see AGENT_ACTIONS.md).

## Process death and recovery (PR #49–#51 semantics)

- Before dispatch: restart resumes from the persisted checkpoint or reports the
  task interrupted with what was verified — nothing is re-fired blindly.
- During/after dispatch but before verification: the effect is **unknown**.
  Recovery never converts a missing callback into success and never repeats an
  irreversible action to "make sure". The user is asked to check/resume where
  the screen state cannot be reconstructed safely.
- During approval/parked: the interrupted-task record renders verified
  progress, what may already have happened, and what needs checking
  (`AniobInterruptedTask`); continuation is explicit and idempotent.
- Terminal persistence is atomic with recovery-data clearing: recovery state is
  removed only after the terminal outcome is durably stored, so a death during
  persistence cannot lose the outcome or resurrect the task as running.
- Conversation ownership: an older task cannot overwrite a newer task's state
  in the same conversation; concurrent conversations keep separate contexts.

## Idempotency / duplicate protection

Execution identities are recorded before side effects (`DeviceActionGateway`,
`AniobActionTransaction`); duplicate action IDs and duplicate submissions are
deduplicated rather than re-dispatched. Delayed Android callbacks arriving after
a terminal state do not reopen it.

## Database version and migrations

Room database **version 10**, 13 entities
(`app/src/main/java/com/aniob/app/db/AniobDatabase.kt`). Migration chain:
1→2 (knowledge columns), 2→3 + 3→4 (`WorkflowDatabaseMigrations`), 4→5 (audit
logs), 5→6 (`OutcomeGuard`), 6→7 (feature combinations), 7→8
(`ConversationStore`), 8→9 (conversation status/tasks/audits), 9→10
(active-task recovery snapshot JSON).

Verified gap: exported schemas committed under `app/schemas/` stop at **6.json**
(7–10 not committed yet). `FeatureCombinationMigrationTest` migrates a v6
snapshot (built from 6.json) through 10 and validates the current schema.
Next Android build must commit the generated 10.json; do not hand-write schema
JSON. No destructive fallback migration is configured — upgrades run the chain.

## Known limits (honest)

- Process-death *during* an Android dispatch cannot always be resolved without
  the user looking at the affected app; the UI labels it unknown/interrupted.
- Instrumented process-death tests need a device/emulator; CI covers the
  JVM-level state machine (`AniobInterruptedTask` tests, execution wiring
  Robolectric tests), not hardware kills. See TESTING_AND_EVALUATION.md.
