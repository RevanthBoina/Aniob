# Device compatibility

Recorded honestly: CI proves JVM/Robolectric behaviour on `ubuntu-latest`
temurin-17. It does **not** prove any physical device. Rows below are
**Not verified** on hardware unless a dated device run is added here with the
evidence fields from TESTING_AND_EVALUATION.md.

| Requirement | Value (source) |
| --- | --- |
| minSdk / targetSdk / compileSdk | 30 / 35 / 35 (`app/build.gradle.kts`) |
| CPU ABI shipped | arm64-v8a only (`abiFilters`) |
| JDK / Gradle | 17 / wrapper 9.3.1 (SHA-pinned, committed) |
| Local inference | LiteRT-LM / llama.cpp native engines (`arm64-v8a` .so) — device-verified only |

## Known device-variance risks (by mechanism)

- **Accessibility variance**: OEM a11y throttling/killing, nodes without
  text/content-desc, custom-rendered (Canvas/Flutter) controls with no a11y
  tree — grounding fails closed; coordinate fallback requires a real node.
- **Torch**: CameraManager characteristics differ; devices in use by the camera
  (or multi-camera HAL quirks) fail torch with a plain message.
- **Notification listener**: OEM battery savers delay binding; hub reports
  "still connecting" instead of empty results.
- **Media sessions**: `MediaController` scopes vary by player app; now-playing
  may be informational-only.
- **All-files access**: OEM settings paths differ; the in-app blocked reason
  names the AOSP path, picker (SAF) path is the portable fallback.
- **Location providers**: `getLastKnownLocation` may be stale/absent → honest
  failure, never a fabricated fix.
- **Emulator vs hardware**: emulators exercise the a11y/device paths but not
  telephony, real notification posting, clipboard focus rules, or OEM process
  killers. Label emulator runs as such.

## Adding a device row

`device/OEM | Android/API | commit | date | tier | scenarios passed | failures`
— append below this line when a real run happens; do not backfill from CI.
