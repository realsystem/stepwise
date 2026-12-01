# Implementation report

Date: 2026-11-30. Version 0.1.0.

## Summary

The repository was empty, so Stepwise was built from scratch (see [AUDIT.md](AUDIT.md)). All features in the brief are
implemented in code, with automated tests for the business logic. On 2026-11-30 the signed, R8-minified release APK was
installed on a real phone and counted a 150-step walk correctly (the owner's manual test; phone model and Android version
not recorded). Nothing else has been run on a device, and nothing has been tested against the real Google, Drive or
Health Connect services. Those are the open items.

## Build results (this PC, 2026-11-30)

| Command | Result |
|---|---|
| `assembleDebug` | success, 83.7 MB debug APK (unshrunk) |
| `testDebugUnitTest` | success: 169 tests, 0 failures |
| `lintDebug` | success: 0 errors (4 warnings: newer Kotlin version available for two plugins, `screenWidthDp` use, protected-broadcast receiver note). The Kotlin compiler also reports a deprecated Vico `columnSeries` call and deprecated `hiltViewModel` imports |
| `assembleDebugAndroidTest` | success (compiled, not run) |
| `assembleRelease` | success, 5.4 MB, **unsigned** (no keystore here), R8 on |
| `bundleRelease` | success, 6.9 MB AAB, **unsigned** |

## Features

| # | Feature | Status |
|---|---|---|
| 5 | Step counting engine (baseline, delta, reboot, reset, duplicates, negatives, midnight split, time zone, DST, process death, boot recovery, sensor health) | Implemented and unit tested. Sensor reads on real hardware **not tested** |
| 6 | Room database with entities, indexes, transactions, no destructive migration | Implemented, tested. 12 tables (the 9 required plus collection state, manual correction history, calendar reminders) |
| 7 | Dashboard | Implemented; UI smoke tested on the JVM |
| 8 | Statistics (5 periods, comparisons, weekday/weekend, monthly, records, streaks, thresholds, lifetime) with charts | Implemented and tested. Charts show missing days as empty bars; the text states how many days have no data |
| 9 | Goals with history and weekday goals, minimum target | Implemented and tested |
| 10 | Nine notification types, custom times, no duplicates, offline | Implemented and tested with WorkManager test tools and Robolectric. Real delivery timing under Doze **not tested** |
| 11A | Calendar daily events | Implemented and tested against a mock server (create, update, no duplicates after restart/failure, retry, token refresh, deleted events, history sync) |
| 11B | Calendar reminders | Implemented (daily, weekly, monthly, custom walking reminder as recurring events). The custom reminder's title cannot be edited in the UI |
| 11 | Google OAuth | Implemented with the Identity Services AuthorizationClient. **Needs your Google Cloud client** ([setup](GOOGLE_CALENDAR_SETUP.md)); not run against Google |
| 12 | Health Connect (permission, read, daily aggregate, source attribution, revocation, source strategies) | Implemented; permission handling tested with a mocked gateway. The real Health Connect client **not run** |
| 13 | CSV and JSON export, import with preview, duplicates and conflicts, Storage Access Framework | Implemented and tested (logic). SAF pickers **not run** |
| 14 | Automatic backup (folder, optional Drive, frequency, throttling, versioning, verification, restore, failure notification) | Implemented and tested with an in-memory store. Drive upload and folder (SAF) store are **untested** against the real services; restore from Drive is in the service but has no screen (folder restore does) |
| 15 | Glance widget with real database values | Implemented; data loader tested. The widget has **not been rendered** on a launcher |
| 16 | Settings | Implemented (goals, weekday goals, units, theme, source, Health Connect, backup, export/import, correction history, privacy, about and licenses, delete all) |
| 17 | Privacy and security | Implemented; see [PRIVACY.md](PRIVACY.md) |
| 18 | Battery | Design avoids polling and services ([ARCHITECTURE.md](ARCHITECTURE.md)). The 24-hour device measurement was **not done** |
| 19 | Tests | Unit, JVM integration and UI smoke tests pass. Device tests written, not run |

## Not completed

- Run on a physical Android 10 to current device, and the 24-hour battery test. The PC has hardware virtualization
  turned off (no emulator) and no phone was connected. Procedure: [DEVICE_TEST_PLAN.md](DEVICE_TEST_PLAN.md).
- Signed release: needs your keystore (`keystore.properties`).
- Verification against real Google Calendar, Drive and Health Connect.
- Translations: all text is English and written in code, not in string resources.
- Drive backup restore screen (service support exists).

## Known limitations

- Steps between the last reading before a reboot and the reboot are lost; steps across midnight with a long gap are
  split by time and marked as estimates.
- Background timing is approximate on every Android version (Doze), and some vendors restrict it further.
- Health Connect exposes about 30 days of history.
- Distance, calories and active minutes are estimates (stride is 41.5% of height, 0.5 kcal per kg per km, 100 steps per
  active minute).
- The R8 keep rule is broad (`app.stepwise.**`); the release build was compiled but not run.

## Required external configuration

1. Google Cloud OAuth Android client (package `app.stepwise` plus the SHA-1 of each signing key) for Calendar and Drive.
2. A release keystore for signed builds.
3. On the phone: Health Connect installed (Android 10 to 13) if you want that source.

## Install and test

```
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Then follow [DEVICE_TEST_PLAN.md](DEVICE_TEST_PLAN.md) and fill in the battery table.
