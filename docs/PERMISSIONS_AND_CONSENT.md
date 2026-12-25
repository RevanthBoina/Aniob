# Permissions and consent matrix

Source: `app/src/main/AndroidManifest.xml` +
`device/AniobCapabilityProbe.kt` + `capability/AniobCapabilityManifest.kt`
(`blockedReason` is the runtime gate; the manifest prompt and the Android
dispatcher share it).

| Permission / special access | Needed for | Essential? | Trigger | Denied behaviour | Data handling |
| --- | --- | --- | --- | --- | --- |
| Accessibility service (special access) | screen observation, gestures, screenshot, otp_paste, clipboard_paste | Core for UI tasks; device commands without a11y still run | User enables in Settings; prompts name the exact page | Manifest lists tools as OFF; blocked commands name Settings > Accessibility (opened once per process) | Observations stay on device except prompt text sent to the selected model |
| Notification listener (special access) | notification_list/dismiss/reply/action, OTP detection, media_now_playing | Optional per feature | User grants; `needsNotificationAccess` gates commands | Blocked reason names the settings page; other commands unaffected | Notification text returns to the acting model; OTPs masked/TTL/consumed |
| `POST_NOTIFICATIONS` | foreground-service/task notifications to the user | Optional | System prompt on first use | Agent still runs; fewer user notifications | n/a |
| `FOREGROUND_SERVICE` (+ `SPECIAL_USE`) | long-running task service | Core for background tasks | Declared in manifest | n/a (install-time) | n/a |
| `SYSTEM_ALERT_WINDOW` (overlay) | floating status overlay | Optional | User grants special access | Overlay absent; agent unaffected | n/a |
| `CAMERA` | torch (camera HAL) on some devices | Feature-optional | Torch commands | Torch fails with a plain reason | No images captured for torch |
| `CALL_PHONE` | `call` command | Feature | Call action (CONFIRM approval first) | Blocked; names Settings > Apps > Aniob > Permissions (opened once) | Number reaches the dialer; prompt-side it is in the model request |
| `READ_CONTACTS` | name→number resolution for call/message device commands | Feature | Contact-name arguments | Explicit number still works; name lookup blocked with exact setting | Lookups are on-device; candidates shown only in the clarification question |
| `ACCESS_FINE/COARSE_LOCATION` | `location_share` | Feature | Share-location command (CONFIRM) | Blocked; names app permissions | Location goes to the user-chosen share target, opening a share sheet — not sent by Aniob itself |
| `ACCESS_NOTIFICATION_POLICY` (DND access) | `dnd_on/off` | Feature | DND commands | Settings page named | n/a |
| `MODIFY_AUDIO_SETTINGS` | volume/media commands | Feature | Volume commands | Commands fail plainly | n/a |
| `SET_ALARM` | alarm/timer intents | Feature | Alarm commands | Clock app fallback may open editor | n/a |
| `READ_EXTERNAL_STORAGE` (≤ API 32) / `READ_MEDIA_*` | MediaStore file queries | Feature | file_find/open/read | Blocked or narrowed (doc_pick SAF path needs no broad access) | File *contents* only via file_read/doc_pick, to the acting model |
| `MANAGE_EXTERNAL_STORAGE` (all-files) | broad file search | Feature (narrow alternative exists) | file_find/open/read without a SAF uri | Blocked; prompt suggests doc_pick (system picker) or a SAF uri | Prefer picker grants; all-files is the fallback, not the default ask |
| `INTERNET` / `ACCESS_NETWORK_STATE` | model providers, model downloads, update checks | Core for cloud/local-server models | Provider calls | Local models unaffected | See PROVIDERS_AND_EGRESS.md |
| `REQUEST_INSTALL_PACKAGES` | user-initiated in-app APK updates from GitHub Releases | Optional | User taps Download & install in Settings → App updates | Opens Android's "Install unknown apps" toggle for Aniob; fallback release-page link remains available | Only HTTPS GitHub release URLs, fail-closed SHA-256 + signing-certificate verification; Android still prompts the user |
| `USE_FULL_SCREEN_INTENT`, `WAKE_LOCK`, `VIBRATE` | task alerts/wakefulness | Support | — | — | n/a |

## Consent rules

- Special-access and dangerous permissions are requested at the point of need
  (blocked reason + settings page), never at first launch en masse.
- Dangerous *effects* (call/send/reply/share/notify-button) require per-action
  approval through `AskPolicy`; the ask level (OFF/BALANCED/CAREFUL) changes
  ordinary prompting only — money/secret/delete always ask, hard protocol
  blocks never ask (they refuse).
- Revocation is Android's: flipping any grant off immediately changes the live
  probe (`AniobCapabilityProbe.snapshot` per step), so prompts and dispatch
  stop advertising/executing the capability.
