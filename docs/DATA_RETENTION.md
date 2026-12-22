# Data retention and deletion

No numeric TTL claims are made beyond what the source implements; where a
store has no implemented retention limit it is marked **indefinite (user-
deletable)** — a known gap tracked in ROADMAP.md, not a silent promise.

| Data | Store | Retention (as built) | Deletion path |
| --- | --- | --- | --- |
| Chat turns / conversations | Room `conversations`, `chat_messages` (`ConversationJournal`) | Until user deletes the conversation | `ConversationDao.deleteConversation` (FK cascade to tasks/audits); Trust Center/history UI |
| Task outcomes / audit log | Room `task_outcomes`, `audit_logs` (hash-chained, sanitized payloads) | Indefinite (user-deletable via history clearing) | History clear in UI; DAO deletes |
| Active/recovery task state | Room `active_tasks` + recovery snapshot JSON | Cleared on durable terminal persistence; interrupted rows kept for user resume | Terminal commit; task clear DAO |
| Event logs (tracker) | Room `event_logs` | Pruned to newest N (`prune` keeps `keepCount`) | Automatic prune + tracker views are read-only over Room |
| Session scores / feature-combination runs | Room `session_scores`, `feature_combination_runs` | Indefinite (small metadata rows) | History clearing |
| OmniRoute API key | Encrypted prefs `aniob_secrets` (Keystore) or session memory | Persistent (secure) / process-lifetime (session-only, ADR-0001) | Clearing Cloud AI in Settings writes blank (removes entry + legacy copies) |
| Base URL / model / prefs | `aniob_prefs` (plaintext, non-secret) | Until changed/cleared | Settings fields |
| Account tokens | Keystore-sealed files (`AniobEncryptedFileStores`) | Until sign-out/provider deletion | Sign-out cancels sign-in then clears state (AGENTS.md) |
| Memories / user facts | DataStore `aniob_knowledge` + Room knowledge base | Indefinite (user-visible/editable) | Trust Center forget/delete (must clear DataStore **and** dependent rows/indexes — verify per store in MEMORY_SKILLS_LEARNING.md) |
| Skills (draft/approved) | skill files + Room macros | Until revoked/deleted in Skills UI | Revoke/delete; drafts never auto-run |
| Replay trajectories | Room macros (`AppKnowledgeBaseEntity`), trajectory codec payloads | Indefinite (verified only) | Knowledge-base delete by signature |
| OTP codes | `AniobNotificationHub` memory | TTL-bounded (`OTP_TTL_MS`), consumed on paste, whichever first | Consumption/TTL; never persisted |
| Screenshots | memory (request-scoped base64) | Request lifetime | Never written to disk by the provider path |
| Egress ledger | memory ring (500 events, categories only) | Process lifetime | `AniobEgressLedger.clear()` |
| Model downloads | app files (user-downloaded weights) | Until user deletes the model | Models UI delete |
| Fine-tuning exports | user-chosen files | User-managed | Explicit export only; user deletes the file |
| Diagnostic exports | user-initiated file | User-managed | Preview + redaction before export (TESTING_AND_EVALUATION.md) |

## Backup / transfer

Cloud backup and device-to-device transfer exclude **all** domains (root,
file, database, sharedpref) in both `backup_rules.xml` (legacy) and
`data_extraction_rules.xml` (API 31+). Restoring Aniob on a new device starts
clean: no chats, keys, tokens, or skills transfer. This is deliberate — secrets
and histories do not silently follow the user to a new device.

## Deletion correctness rules

Deleting a conversation/knowledge item must remove dependent rows (FK cascades),
DataStore entries, and in-memory indexes/caches (remember cache, working
memory, fused indexes) so deleted content cannot be rehydrated into a prompt or
replayed. Where a store's UI delete only hides a row today, that is a tracked
gap (ROADMAP.md), not a completed deletion.
