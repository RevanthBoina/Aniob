# ADR-0001: Secret-store security levels (remove software-derived fallback)

Status: Accepted (implemented in PR #52). Context: `AniobSecretStore` fell back
to AES-GCM with a key derived as SHA-256(packageName + salt), where the salt was
stored in the same plaintext prefs file as the ciphertext. Possession of that
one file was therefore sufficient to decrypt the OmniRoute API key: the scheme
provided obfuscation, while `isAvailable` unconditionally returned `true` and
the UI claimed secure storage.

Alternatives considered: (1) keep fallback but rename claims — rejected, the
ciphertext is still decryptable by any reader of the file; (2) fail closed
(refuse to save) when the Keystore store is unavailable — rejected as the only
mode: it strands users on devices/test environments where encrypted prefs fail
transiently, and the UI already had an honest refusal path that was dead code;
(3) **chosen**: persist only via Keystore-backed encrypted prefs; when that is
unavailable hold the key in process memory only (SESSION_ONLY), never write a
weakly-derived copy, and tell the user at save time.

Consequences: `securityLevel`/`isSecurelyPersisted` carry the real claim;
`isAvailable` means only "accepted without plaintext-on-disk". Legacy values
(plaintext or old ciphertext) are migrated once on read — the old derivation is
retained read-only, requiring the pre-existing salt and never creating a new
one — then deleted from the plaintext file. Migration concern: a device that
migrates while SESSION_ONLY keeps the key for that session only; rollback to a
pre-ADR build reads the encrypted-prefs value first, so secure-store keys
survive downgrade, session-only keys require re-entry (documented in
RELEASE_AND_RECOVERY.md).
