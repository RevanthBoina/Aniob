# Release, signing and recovery

## Build (verified commands)

```bash
./gradlew :core-agent:test :app:testDebugUnitTest :app:lintDebug --console=plain
./gradlew :app:assembleDebug --console=plain   # needs a local debug keystore (see AGENTS.md)
bash scripts/ci-preflight.sh                   # catalog-URL guard needs network access
```

Toolchain: JDK 17, Gradle **9.3.1 wrapper committed** (`gradle/wrapper/`,
distribution SHA-256 pinned), Android SDK 35, minSdk 30. (An older README line
claimed no wrapper was committed — corrected; the wrapper JAR is in the repo.)

## Signing

- Debug: local `debug.keystore` (never committed; CI generates its own).
- Release: **never** the debug key. `app/build.gradle.kts` reads
  `KEYSTORE_PATH` / `STORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD` from the
  environment; `.github/workflows/release.yml` supplies them from protected
  secrets (`RELEASE_KEYSTORE_BASE64`, `RELEASE_STORE_PASSWORD`,
  `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`) and fails if absent. No signing
  material in commits, logs, or reports.
- Automatic versioning: `app/build.gradle.kts` accepts `VERSION_CODE` and
  `VERSION_NAME` from the environment (falling back to the checked-in defaults
  for local builds). `.github/workflows/release.yml` checks out full git history
  (`fetch-depth: 0`), sets `VERSION_CODE` monotonically from the commit count
  (never below `5`), sets `VERSION_NAME` from the pushed `v*` tag, and runs
  `apksigner verify --print-certs` so every release logs its public signing
  certificate SHA-256 fingerprint.

## In-app updates

- Settings → **App updates** (`AniobAppUpdatesCard`) checks
  `https://api.github.com/repos/RevanthBoina/Aniob/releases/latest` via
  `AniobUpdateChecker` (strict HTTPS + GitHub host allowlist, skips drafts and
  prereleases).
- `AniobAppUpdater` downloads the release APK into `cacheDir/updates/`, verifies
  its SHA-256 checksum (from GitHub's asset `digest` or `checksums.txt`, fail
  closed), verifies `packageName`, `longVersionCode`, and signing certificate
  match the installed app, and launches Android's installer through the existing
  `FileProvider` (`${applicationId}.workflow.fileprovider`).
- Switching once from a debug-key build to a release-key build still requires
  one manual uninstall (reported clearly as a different signing key); after
  that, all releases signed with the same keystore update in place. Android
  still asks for one-time "Allow from this source" permission and user
  confirmation of the system update prompt.

## Credential migration (ADR-0001)

Upgrading from a build with the software-derived fallback: the first key read
decrypts the legacy ciphertext in place (existing salt), stores the key in
Keystore-backed encrypted prefs (or session memory if the Keystore store is
unavailable), and deletes the legacy on-disk copies. No user action needed; on
SESSION_ONLY devices the user re-enters the key after restart and is told so at
save time. Rollback to an older build after migration: the key exists only in
the encrypted prefs/session — older builds read encrypted prefs first, so a
secure-store value remains readable; a session-only value is simply re-entered.

## Database recovery

Room v10 with the full 1→10 migration chain (no destructive fallback). Before
shipping a schema change: add the migration, commit the new exported schema
(current gap: schemas 7–10 not yet committed — generate via a build and commit
`app/schemas/.../10.json`), extend `FeatureCombinationMigrationTest`-style
coverage from the oldest committed snapshot, and keep historical rows intact.

## Task recovery operations

Interrupted tasks are user-resumable from chat/history; recovery rows clear
only on durable terminal persistence. Support flow: ask for the task ID +
outcome label from History, then a redacted diagnostic export. Never ask the
user to paste keys, OTPs, or full prompts into an issue.

## Rollback

Revert the offending commit on the release branch; database migrations are
forward-only, so a rollback build must tolerate the newer schema (additive
columns/tables only in 9→10 style) — plan schema changes to be downgrade-safe
where feasible, and say so in the PR.
