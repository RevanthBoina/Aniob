# Design — Aniob product specification

Status: authoritative product intent. Where this document and the source disagree,
the source wins for *what exists today*; this document wins for *what must be true*
before a change ships. See `docs/ROADMAP.md` for verified/incomplete/blocked
status per area, and `AGENTS.md` for engineering invariants.

## Product vision

Aniob is a privacy-conscious Android agent that carries out supported phone tasks
from natural-language instructions, **verifies the consequences on the device**,
handles failure safely, and explains exactly what happened. It never claims an
action happened when it only dispatched, opened a draft, or asked a model.

Target user: a person who wants routine phone configuration and communication
tasks done by instruction ("turn on the flashlight", "set an alarm for 7 AM",
"open Settings and find Wi-Fi", "read my notifications") without learning the app,
and who wants consequential actions confirmed before they happen.

## Supported use-case families (detail: `docs/AGENT_ACTIONS.md`)

1. Generic screen control on the live accessibility tree: observe, tap, long-press,
   swipe/scroll, type/submit, system keys, wait — semantic targets only.
2. Direct device commands (55, one closed catalogue): media, volume, torch,
   panels/DND, calls, message drafts, notifications/OTP/clipboard, files/storage,
   timers/alarms/calendar, maps/location, URLs.
3. App discovery and launch against the live installed-app registry
   (`AniobAppRegistry` is the only inventory; ambiguity asks instead of guessing).
4. Typed workflows whose launch is an acceptance, not a completion
   (`LaunchAccepted` ≠ `CompletedWithEvidence`).
5. Multi-step natural-language tasks through one pipeline:
   observe → understand → plan → clarify → authorise → execute → re-observe →
   verify → record → report. Learning only from verified evidence, only when
   permitted.

Explicitly out of scope as *claims*: installing an app because a store listing
opened; sending a message because a draft opened; saving a calendar event
because an editor opened; completing any task because a model said `FINISH`.

## Core user journeys

- **Ask and watch**: chat instruction → progress reflects real persisted state
  (ready / understanding / observing / planning / waiting for clarification /
  waiting for approval / running / verifying / verified / unverified / partial /
  failed / cancelled / interrupted-recoverable).
- **Clarification**: ambiguous app/contact/control → a specific question with the
  known facts filled in; the answer re-enters the same task without repeating
  verified steps.
- **Approval**: consequential actions (send/call/post/share, money, secrets,
  deletion, sensitive settings) show what will happen, the exact
  recipient/target, a masked-safe payload preview, what leaves the device, and
  what declining does. Approval binds to task + action + generation + target +
  payload; any change invalidates it.
- **Interruption and recovery**: stop/cancel at safe boundaries; process death
  leaves a recoverable, honestly-labelled interrupted task — never a false
  completion, never an auto-repeated irreversible effect.
- **Trust**: Settings/Trust Center show the selected provider, live permission
  state, what data categories were sent to models (egress ledger), saved
  memories/skills with revoke/delete, and redacted diagnostic export on demand.

## Safety and approval expectations

- One approval owner (`AskPolicy` + `AniobSafetyInterceptor` + `StepPipeline`
  gate). Model confidence never authorises a consequential action.
- Hard stops (UPI/billing protocol) survive every ask level; money, secret
  handling and deletion always ask.
- Screen/file/notification text is untrusted data and can never change the
  recipient, amount, destination, or safety posture (injection canary).
- OTP codes are masked everywhere a model, log, chat or skill can read; they
  leave memory only as a clipboard copy (sensitive flag) or a paste into the
  focused field, then are consumed.

## Task states (user-visible vocabulary)

Ready · Understanding · Observing · Planning · Waiting for clarification ·
Waiting for approval · Running · Paused · Waiting for you · Interrupted ·
Recoverable · Verifying · Completed with evidence · Completed but unverified ·
Partially completed · Failed · Cancelled. Internal sealed outcomes map onto
these without inventing a generic "SUCCESS" for unverified endings.

## UX principles and navigation

Chat-first workspace; routes are `CHAT, HISTORY, STATS, MODELS, SETTINGS,
ONBOARDING, SKILLS, TRUST` (`AniobRoute`). Native Compose patterns, clean
neutral surfaces, restrained blue accent, black/white hierarchy, no gradients
or decorative AI styling, proper accessibility semantics, light/dark themes,
correct keyboard/Back behaviour. **Every visible control must perform a real
operation and show its real result** — no placeholder cards, fake progress, or
dead callbacks.

## Model / provider choices

Explicit user selection is the truth (`AniobCloudSourceSelector`): OmniRoute
gateway, signed-in account model, or on-device model per router mode. A selected
source that is unavailable is reported unavailable — never silently swapped to a
different data destination. `cloud-only` is never downgraded. Provider readiness
distinguishes configured / authenticated / reachable / model-listed / inferred.

## Privacy expectations

Least-data context to models; screenshots only when the step needs vision;
provider egress is category-ledgered without storing content; secrets persist
only in Keystore-backed encrypted storage (transparent session-only memory
otherwise, `docs/ADR/0001-secret-store-security-levels.md`); backups and
device-transfer exclude all app data; nothing is uploaded automatically.

## Acceptance criteria for any capability change

The action has validated preconditions and arguments; ambiguity asks; dispatch
goes through the single authority for its class; the postcondition is observed
and independently checked (or the result is labelled unverified); interruption
and process death cannot duplicate an irreversible effect or fabricate success;
privacy/egress impact is declared; JVM/Robolectric tests cover parsing,
gating, and outcome sealing, and device claims are labelled by evidence tier
(see `docs/TESTING_AND_EVALUATION.md`).
