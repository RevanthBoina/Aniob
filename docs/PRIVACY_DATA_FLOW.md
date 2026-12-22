# Privacy data-flow map

Companion to SECURITY_THREAT_MODEL.md. Classification: **P** public, **Per**
personal, **SP** sensitive personal, **C** credential/secret, **M** derived
metadata.

## Data inventory

| Data | Class | Where it lives | Sent to a model? |
| --- | --- | --- | --- |
| User prompts / chat turns | Per | Room `conversations`, `chat_messages`; conversation journal | Yes — selected provider only, minimum context |
| Screen text / a11y nodes | Per–SP | memory only (observation); step history may summarise | Yes — executor prompt (screen text) when a model step runs |
| Screenshots | Per–SP | memory only (base64 in the request) | Yes — only when the step requests vision |
| App inventory (labels/packages) | M | Room knowledge base; registry TSV in assets | App names reach prompts via catalogues; packages via OPEN_APP |
| Contacts / numbers | SP | Android contacts provider (not copied into Aniob DBs by device commands) | Recipient arguments reach the selected provider in prompts/results |
| Message & notification contents | SP | in-memory notification hub; notification listener service | notification_list/notification_reply results return to the model (OTP-adjacent values masked by the extractor/DLP) |
| OTP / verification codes | C | `AniobNotificationHub` memory, TTL-bounded, consumed on paste | **Never** — masked everywhere model/log/chat-facing; leaves only via clipboard(sensitive)/paste |
| Typed text (incl. passwords typed by user) | SP–C | action arguments in memory; sanitized in audit/learning paths | InputText arguments are planned by models; secure fields are detected (password nodes) and masked in observations |
| Files / document contents | SP | MediaStore/SAF reads on demand; shared-file registry | file_read results return to the model — user-initiated command |
| Provider prompts/responses/tool args | Per–SP | in-memory request/response; not persisted raw by the egress ledger | n/a |
| API keys (OmniRoute), account tokens | C | Keystore-backed encrypted prefs (`aniob_secrets`); Keystore-sealed token store | Key sent only as Authorization to the user-chosen endpoint; tokens never leave to models |
| Task history, approvals, action records | Per | Room (`active_tasks`, `task_outcomes`, `audit_logs`, `conversation_tasks`) | Summaries may enter later prompts (history budget/compression) |
| Memory, skills, replay trajectories | Per–SP | knowledge DataStore, Room macros, skill files | Draft/approved skills only; trajectory archival strips pixel targets |
| Fine-tuning exports | Per–SP | user-initiated files only (builder in `learning/`) | n/a — explicit export with redaction |
| Device info (model, Android, storage, volumes) | M | probed on demand | device-info results go to the acting model |

## Flow (one edge list, all paths)

```
UI/chat/share → ViewModel task context → classifier/router
  → StepPipeline (fresh a11y observation; secure-field masking)
  → planner/model prompt  ──egress──▶  selected provider ONLY
       (OmniRoute gateway | signed-in account | on-device model)
  → parsed action (single parser) → safety/AskPolicy approval binding
  → executor → AniobDeviceControl / accessibility dispatch
  → re-observation + verifier → sealed outcome
  → Room outcomes/audit (sanitized payloads) → UI report/history
  → learning: verified trajectories only → drafts (review-gated) → skills
```

```mermaid
flowchart LR
  UI[Chat UI / share intents] --> VM[ViewModel + task context]
  VM --> OBS[A11y observation<br/>secure-field masking]
  OBS --> PLAN[Router / planner context]
  PLAN -->|selected provider only<br/>categories ledgered| PROV{Model}
  PROV -->|action JSON| PARSE[AniobActionSchema<br/>single parser]
  PARSE --> GATE[AskPolicy + canary + approval]
  GATE --> EXEC[StepPipeline → executor]
  EXEC --> DEV[DeviceControl / a11y gestures]
  DEV --> VER[Re-observe + verify]
  VER --> DB[(Room outcomes/audit<br/>sanitized)]
  VER --> UI
  DB -->|verified only| LEARN[Draft skills / replay]
```

## Egress rules (enforced + ledgered)

- The selected provider is the only destination; an unavailable selection is
  reported, not swapped (`AniobCloudSourceSelector`). `cloud-only` never
  degrades to local; local failures never silently promote to cloud.
- `AniobEgressLedger` records provider, model, sizes, latency and **data
  categories** per request (`USER_PROMPT`, `CONVERSATION_HISTORY`,
  `SCREEN_TEXT`, `SCREENSHOT`, `NOTIFICATION_TEXT`, `FILE_CONTENT`) — categories
  only, never content. In-memory ring (500), not persisted.
- Clipboard reads are DLP-sanitized before the model sees them; notification
  OTPs are masked by `AniobOtpExtractor`/`AniobDlpSanitizer`.
- Account-model requests pass through `AniobSecretRedactor`.

## Storage protection

- Secrets: Keystore-backed encrypted prefs; transparent session-only memory
  when unavailable (ADR-0001). Account tokens: `AniobKeystoreCipher`
  (AES-256-GCM, AndroidKeyStore) behind `AniobAuthRepository` — the only
  reader/writer.
- Backups/device-transfer exclude every domain
  (`res/xml/backup_rules.xml`, `data_extraction_rules.xml`): root, file,
  database and sharedpref are all excluded.
- Room/DataStore live in the app-private directory; that protects against other
  apps on a stock device, not against a rooted device or forensic extraction —
  stated plainly rather than overclaimed. Audit log payloads are sanitized;
  the local hash chain is tamper-evident, **not** tamper-proof (no external
  trust anchor).
