# Build and test

## Requirements

- JDK 17 (Temurin used)
- Android SDK: platform `android-37.2`, build-tools `36.0.0`, platform-tools
- `local.properties` with `sdk.dir=C\:/path/to/Sdk` (git-ignored; Android Studio creates it)

On a machine where Java does not trust the system certificates (corporate proxy, antivirus HTTPS inspection), set
`JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStoreType=WINDOWS-ROOT` (Windows) before running Gradle or `sdkmanager`.

## Commands

| Command | Result |
|---|---|
| `./gradlew assembleDebug` | `app/build/outputs/apk/debug/app-debug.apk` |
| `./gradlew testDebugUnitTest` | all JVM tests (169), reports in `app/build/reports/tests/` |
| `./gradlew lintDebug` | Android lint, report in `app/build/reports/lint-results-debug.html` |
| `./gradlew assembleDebugAndroidTest` | compiles the device tests |
| `./gradlew connectedDebugAndroidTest` | runs the device tests on a connected phone or emulator |
| `./gradlew assembleRelease bundleRelease` | `app-release-unsigned.apk` and `app-release.aab` (R8 enabled) |

## Signing a release

Create `keystore.properties` next to `settings.gradle.kts` (it is git-ignored):

```
storeFile=release.jks
storePassword=...
keyAlias=...
keyPassword=...
```

With it present, `assembleRelease` and `bundleRelease` produce signed outputs. Never commit the keystore.

## Test layout

| Test class | What it covers |
|---|---|
| `StepAccountantTest` (17) | baseline, increments, duplicate, negative, reboot, counter reset, midnight, time zone, DST |
| `StepRepositoryTest` (20) | persistence, restart, corrections, goal history, sources, records, pruning, delete all |
| `DomainTest` (30) | goals, corrections, source rules, periods, statistics, streaks, records, estimates |
| `NotificationLogicTest` (24) | next trigger times (incl. DST), sensor health, texts |
| `CalendarSyncTest` (25) | event content, ids, create, update, no duplicates after restart or failure, retry, token refresh, disconnect, remote deletion, reminders (mock web server) |
| `BackupTest` (23) | backup creation, verification, restore, interrupted and corrupt files, pruning, JSON schema checks, CSV, import preview |
| `WorkIntegrationTest` (20) | WorkManager scheduling, notification delivery and de-duplication, widget data, Health Connect permission handling |
| `UiSmokeTest` (7) | real activity, real Hilt graph and database on the JVM; all five screens open |
| `MigrationPolicyTest` (3) | migration rules |
| `DeviceTests` (4, androidTest) | database restart, sensor access on a real device. **Compiled, not run** |

Robolectric simulates Android. These tests do not replace testing on a real phone; see
[DEVICE_TEST_PLAN.md](DEVICE_TEST_PLAN.md).
