# Agent actions catalogue (source-verified)

Status labels used in this document: **Source inspected**, **Implemented**,
**Unit-tested**, **Robolectric-tested**, **Not verified** (no device run recorded),
**Blocked**. A row marked Implemented/Unit-tested is *not* a claim of physical-device
verification.

This catalogue is generated from the single source of truth
`core-agent/.../domain/DeviceCommand.kt` (55 entries at the time of writing) and
cross-checked against the exhaustive dispatch `when` in
`app/.../device/AniobDeviceControl.kt`: every enum entry has exactly one Android
implementation branch, and the compiler enforces new entries everywhere.

## A. Generic Android UI actions

These are the closed single-action vocabulary parsed by the one parser,
`AniobActionSchema.parseActionJson`, and dispatched through `StepPipeline` →
`AniobActionExecutor`/`AniobGroundingResolver` → accessibility service.

| Tool | Target | Dispatch | Verification |
| --- | --- | --- | --- |
| `TAP` / `CLICK` | required semantic target | grounded tap on the live node | re-observation + `DeterministicVerifier`; evidence-aware unavailable-target handling |
| `LONG_PRESS` | required semantic target | grounded long-press (default 1000 ms) | re-observation |
| `INPUT_TEXT` / `TYPE` | required semantic target + `text` | set-text on the grounded editable node; `submit` presses the IME action | field content / screen criteria |
| `SWIPE` / `SCROLL` | direction required | gesture on the resolved scroll container | screen change |
| `OPEN_APP` | `package_name` | registry-resolved launcher component (never a model-invented package guess without resolution) | foreground package check |
| `SYSTEM_KEY` / `PRESS_KEY` | `BACK`/`HOME`/`ENTER`/`RECENTS` (+ volume keys in the enum) | accessibility global actions | re-observation |
| `WAIT` | `duration_ms`, clamped 200–5000 ms | delay | n/a (no side effect) |
| `FINISH` | `summary` | terminal claim — only accepted with observable success criteria where configured | criteria checked by verifier, not by the model's word |
| `FAIL` | `reason` | terminal failure with a user-actionable reason | n/a |

Hard rules (enforced in `AniobActionSchema`):

- No coordinate field (`x`, `y`, `startX`, …) and no `coord`/`box` target kind is
  accepted from a model — single-action and bundled-plan parsers both refuse them.
  Pixels are derived from the live accessibility tree by `AniobGroundingResolver`.
  Internal healed-node targets (`NormalizedCoordinate`/`BoundingBox` created by
  `StepPipeline`/`BurstTargetGuard` from a live node) never re-enter through the
  parser; trajectory decoders skip recorded steps that name pixels instead of
  replaying them blind.
- Bundled plans (`parseActionBurstOrNull`, 2–`ActionBurst.MAX_ACTIONS` members) are
  reduced to the screen they ground on, re-observed and re-grounded after every
  member by `ActionBurstRunner`; a plan with a deferred tail is never `is_complete`.
- Only a grounded editable node receives `input`; a target-less input needs exactly
  one editable field plus the user's own words.

Implemented types that exist in the sealed `AniobAction` model but are **not**
LLM-emittable wire tools (constructed internally only): `GetScreenInfo`,
`TakeScreenshot`, `GetDeviceInfo`, `GetNotifications`, `GetInstalledApps`,
`Clipboard`, `ConfirmWithUser`. `toActionJson` refuses tools outside the closed
vocabulary.

## B. Direct device commands (`DEVICE_CONTROL`)

Contract columns: **Risk** `CONFIRM` = the step pipeline/safety layer must obtain
user confirmation before dispatch (`AskPolicy` decides by consequence category and
the user's ask level; money/secret/delete always ask). **Completes on dispatch** =
the dispatch itself is the user-visible outcome; when false, opening a draft or
editor is *not* completion and the outcome stays unverified until the run
observes evidence (or the user acts). **Needs** = runtime capability gate checked
by `AniobCapabilityManifest.blockedReason` against a live
`AniobCapabilityProbe.snapshot` before dispatch.

Argument validation: required arguments (including `a|b` alternatives) are enforced
by the parser (`DeviceCommand.missingRequired`); unknown commands are rejected with
the valid list. Ambiguous contact names are never guessed:
`AniobDeviceControl.resolveContact` returns a clarification (`contact_choice`)
when a name matches several numbers.

| Wire | Group | Required args | Optional args | Risk | Completes on dispatch | Needs | Summary |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `media_play_pause` | Media | - | - | LOW | true | - | toggle play/pause of the active player |
| `media_play` | Media | - | - | LOW | true | - | resume playback |
| `media_pause` | Media | - | - | LOW | true | - | pause playback |
| `media_next` | Media | - | - | LOW | true | - | skip to the next track |
| `media_previous` | Media | - | - | LOW | true | - | previous track |
| `media_stop` | Media | - | - | LOW | true | - | stop playback |
| `media_play_search` | Media | query | app | LOW | false | - | search and play a song/artist in a music app |
| `media_now_playing` | Media | - | - | LOW | true | notif-listener | report the current track and player state |
| `volume_set` | Volume | percent | stream | LOW | true | - | set a volume stream to a percentage |
| `volume_up` | Volume | - | steps, stream | LOW | true | - | raise volume |
| `volume_down` | Volume | - | steps, stream | LOW | true | - | lower volume |
| `volume_mute` | Volume | - | stream | LOW | true | - | mute a stream |
| `volume_unmute` | Volume | - | stream | LOW | true | - | unmute a stream |
| `volume_get` | Volume | - | stream | LOW | true | - | read current volumes |
| `torch_on` | Hardware & system | - | then_command, then_delay_ms | LOW | true | - | flashlight on |
| `torch_off` | Hardware & system | - | then_command, then_delay_ms | LOW | true | - | flashlight off |
| `screenshot` | Hardware & system | - | - | LOW | true | a11y | take a screenshot |
| `open_notifications` | Hardware & system | - | - | LOW | false | a11y | pull down the notification shade |
| `open_quick_settings` | Hardware & system | - | - | LOW | false | a11y | open the quick-settings tiles |
| `lock_screen` | Hardware & system | - | - | LOW | true | a11y | lock the phone |
| `hide_keyboard` | Hardware & system | - | - | LOW | true | a11y | dismiss the on-screen keyboard if it is covering a button |
| `open_panel` | Hardware & system | name | - | LOW | false | - | open a system panel: internet|wifi|volume|nfc |
| `open_hotspot_settings` | Hardware & system | - | - | LOW | false | - | open the hotspot/tethering screen to toggle it |
| `dnd_on` | Hardware & system | - | - | LOW | true | - | enable Do Not Disturb |
| `dnd_off` | Hardware & system | - | - | LOW | true | - | disable Do Not Disturb |
| `call` | Calls & messages | number|contact | speaker | CONFIRM | true | - | place a call (speaker=true for speakerphone) |
| `whatsapp_message` | Calls & messages | phone|contact | text | LOW | false | - | open a WhatsApp chat (number or saved contact name) with the text pre-filled; opening the draft does not send it ? the user taps Send, or a later confirmed screen tap does |
| `telegram_message` | Calls & messages | to | text | LOW | false | - | open a Telegram chat (phone, @username or contact name) with text pre-filled |
| `sms_message` | Calls & messages | phone|contact | text | LOW | false | - | open an SMS draft |
| `notification_list` | Notifications, OTP & clipboard | - | package, limit | LOW | true | notif-listener | read recent notifications (codes are masked) |
| `notification_dismiss` | Notifications, OTP & clipboard | - | match, package, key, all | LOW | true | notif-listener | dismiss notifications (all=true, or match=<words in it>, package, key) |
| `notification_reply` | Notifications, OTP & clipboard | text | match, package, key | CONFIRM | true | notif-listener | reply inline to a messaging notification (match=<sender or words>) |
| `notification_action` | Notifications, OTP & clipboard | title | match, package, key | CONFIRM | true | notif-listener | press a notification button by its title (asks first: a notification button can send, call, delete or pay) |
| `otp_status` | Notifications, OTP & clipboard | - | - | LOW | true | notif-listener | is a fresh verification code waiting (never reveals digits) |
| `otp_copy` | Notifications, OTP & clipboard | - | - | LOW | true | notif-listener | copy the newest verification code to the clipboard |
| `otp_paste` | Notifications, OTP & clipboard | - | - | CONFIRM | true | a11y+notif-listener | type the newest verification code into the focused field |
| `clipboard_get` | Notifications, OTP & clipboard | - | - | LOW | true | - | read the clipboard text |
| `clipboard_set` | Notifications, OTP & clipboard | text | - | LOW | true | - | put text on the clipboard |
| `clipboard_paste` | Notifications, OTP & clipboard | - | - | LOW | true | a11y | paste the clipboard into the focused field |
| `file_find` | Files & storage | - | query, kind, within_hours, older_than_days, limit, extension | LOW | true | - | query MediaStore: kind=pdf|image|screenshot|download|audio|video|document; extension=py|xlsx|... for file type |
| `file_open` | Files & storage | - | query, kind, uri, within_hours | LOW | false | - | open the newest match (or a uri) in its viewer |
| `file_read` | Files & storage | - | query, kind, uri, within_hours, limit | LOW | false | - | read the text of a file found by query/uri or picked from a cloud provider (Drive etc); pdf/docx/pptx/xlsx are extracted best-effort (pdf reports limits honestly) |
| `file_shared` | Files & storage | - | limit, query | LOW | true | - | list files received into or picked by Aniob (shared via WhatsApp, Drive picker, share sheet) |
| `doc_pick` | Files & storage | - | kind, mime | LOW | false | - | open the system document picker for cloud/local files (Kind: pdf|document|presentation|spreadsheet|image|any) |
| `installed_apps` | Hardware & system | - | limit, query | LOW | true | - | list launchable apps installed on the device (name and package) |
| `storage_info` | Files & storage | - | - | LOW | true | - | free and total storage |
| `timer_set` | Timers, alarms & calendar | seconds|minutes | label | LOW | true | - | start a countdown timer |
| `alarm_set` | Timers, alarms & calendar | hour, minute | label | LOW | true | - | set an alarm (24h clock) |
| `alarm_dismiss` | Timers, alarms & calendar | - | mode, label | LOW | true | - | dismiss the ringing/next alarm (mode=next|all or label) |
| `alarms_show` | Timers, alarms & calendar | - | - | LOW | false | - | show the alarm list |
| `calendar_insert` | Timers, alarms & calendar | title | begin, end, location, description | LOW | false | - | open a prefilled calendar event/reminder (begin/end as ISO 2026-03-05T09:00); the run continues and taps the editor's save control when it can identify it, and never reports the event saved without observable evidence |
| `navigate` | Maps & location | destination | mode | LOW | true | - | start turn-by-turn navigation in a maps app (mode=d|w|b|l) |
| `maps_search` | Maps & location | query | - | LOW | true | - | search places on the map |
| `location_share` | Maps & location | - | - | CONFIRM | false | - | open the share sheet with the current location |
| `open_url` | Web | url | browser | LOW | true | - | open an http(s) URL directly, optionally in a browser package |

All 55 rows: Implemented (dispatch branch present) + Unit-tested
(`DeviceControlSchemaTest`, `AniobReflexResolverTest`, safety/ask-policy tests).
Physical-device verification per row is **Not verified** in this repository unless
a device run is recorded under `docs/DEVICE_COMPATIBILITY.md` — CI runs JVM and
Robolectric tests only, never instrumentation on hardware.

Notes on honesty boundaries:

- `whatsapp_message` / `telegram_message` / `sms_message` open a pre-filled draft
  (`completesOnDispatch=false`). They do not send. A later screen tap on Send goes
  through `StepPipeline` + consequence classification like any other commit.
- `calendar_insert` opens a pre-filled editor; "event saved" requires observable
  evidence (editor save control acted on + criteria), never the dispatch alone.
- `notification_action` presses an arbitrary app-provided notification button, so
  it is `CONFIRM` risk and `reachesOutside`: `AskPolicy` treats it as SEND and
  escalates to SECRET/DELETE/MONEY by the button title.
- `otp_status` never reveals digits; codes leave memory only via `otp_copy`
  (clipboard, sensitive flag) / `otp_paste` (typed into the focused field, then
  consumed from `AniobNotificationHub`).
- `clipboard_get` returns DLP-sanitized text (`AniobDlpSanitizer`, 300-char cap)
  because the result is fed back to a model.

## C. Typed workflows

`core-agent/workflow/WorkflowModels.kt` defines the typed workflow surface:
`OpenApp`, `OpenWebsite`, `SharePayload`, `ChooseDocument`, `EditText`, `SaveCopy`,
`ReplaceDocument`, `ReadPage`, `DelegateExistingTask`. Results are sealed and
distinct: `LaunchAccepted`, `WaitingForUser`, `CompletedWithEvidence`,
`UserReportedCompletion`, `Failed`, `Cancelled`, `EffectUnknown`. **Launch
accepted is never reported as task completion**; only `CompletedWithEvidence`
(evidence kind + detail) counts as verified. The Android host is
`app/workflow/WorkflowActionHost.kt` + `WorkflowCoordinator.kt`, approvals via
`ApprovalController.kt`/`ApprovalFingerprint.kt` (bound to operation identity,
destination and payload hash).

## D. Per-action contract (applies to every row above)

| Element | Rule |
| --- | --- |
| Intent | The user's instruction, never text copied from a screen/file/notification. Screen content is untrusted data (prompt-injection canary in `StepPipeline`). |
| Preconditions | Live probe (`AniobCapabilityProbe`) + fresh observation; missing capability → blocked with the exact setting named, opened once per process. |
| Target | Semantic only (SoM index / resource id / text / content-desc on the live tree); ambiguous contact/app/control matches ask a clarification instead of guessing. |
| Approval | `AskPolicy` consequence categories (MONEY/SECRET/DELETE always ask; SEND asks unless the user set OFF) over the *grounded* action; `CONFIRM` device commands ask regardless of model confidence. |
| Dispatch | One authority per class: UI actions via `StepPipeline`; device commands via `AniobDeviceControl.execute` (capability pre-check included). No parallel executors. |
| Evidence | Android return value + fresh re-observation; `completesOnDispatch` only where dispatch *is* the outcome (torch, volume, media keys, …). |
| Retry | Never auto-repeat an irreversible command (send/call/delete/pay) whose outcome is unknown; unknown stays `EffectUnknown`/unverified and is re-observed if safe. |
| Cancellation | Task input channel + step-boundary checks; an effect already dispatched is reported as happened/unknown, never claimed rolled back. |
| Privacy | OTP digits never enter model-readable text/logs/skills; clipboard reads are sanitized; egress categories are ledgered (see `docs/PRIVACY_DATA_FLOW.md`). |
| Report | Completed-with-evidence, partially completed, failed, cancelled, or unverified — the sealed outcome persisted by `OutcomeStore`/`OutcomeGuard` (VERIFIED requires an evidence reference). |

## E. Reflex (no-model) surface

`AniobReflexResolver` maps deterministic phrases (torch, volume, media, timers,
alarms, dial/URL/settings panels, …) directly to device commands or intent
shortcuts. `CONFIRM`-risk commands are never reflexes, and multi-goal sentences
are left to the model/planner. Reflex completion follows the same
`completesOnDispatch` honesty rule as model-emitted commands.
