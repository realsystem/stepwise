# Stepwise

A privacy-first, open-source Android pedometer and activity tracker. It counts steps with the phone's own step
counter, stores everything on the device, and keeps years of daily history. No ads, no analytics, no account.

Calendar sync, Health Connect and Google Drive backup are optional. The app is fully usable without any of them.

> Status: feature complete, built and tested on a PC (169 automated tests, lint clean). It has **not** been run on a
> physical phone or emulator yet. See [docs/IMPLEMENTATION_REPORT.md](docs/IMPLEMENTATION_REPORT.md) for exactly what is
> verified and what still needs a device.

## Features

| Area | What it does |
|---|---|
| Step counting | Reads `TYPE_STEP_COUNTER`, turns cumulative readings into per-day totals. Handles reboot, counter reset, duplicates, midnight, time-zone and DST changes |
| Today | Progress ring, goal, percentage, estimated distance, calories and active minutes, streak, sensor health, previous days, manual correction |
| Statistics | Day, week, month, year and all time: totals, averages, best and worst day, goal rate, distance, comparison with the previous period, weekday and weekend charts, monthly trend, records, streaks |
| Goals | Default goal, per-weekday goals, minimum target. A change applies from today; earlier days keep their goal |
| Notifications | Goal achieved, morning and afternoon progress, inactivity, evening summary, weekly and monthly summary, sensor warning, backup failure. Each can be switched off and most have a custom time |
| Calendar (on the phone) | One all-day event per day (title `Walking - 8,426 steps`), plus optional recurring reminder events, written through the Android Calendar Provider (no Google sign-in). Idempotent: no duplicates |
| Health Connect | Optional read-only source. One source is chosen per day; the two are never added together |
| Backup | Local folder (Storage Access Framework) and optional Google Drive app-data folder. Verified before it is kept, versioned, restorable |
| Export and import | CSV and JSON, with a preview and conflict handling before anything is changed |
| Widget | Jetpack Glance widget showing today's real value, goal and progress bar |

## Install and use

1. Install the APK (or build it, see below).
2. Open Stepwise and allow **Physical activity** (needed to read the step counter) and, on Android 13+, **Notifications**.
3. Tracking starts automatically after the first permission grant. Steps are read about every 15 minutes in the
   background and continuously while the app is open.

Requires Android 10 (API 29) or newer and a phone with a step counter sensor (nearly all phones have one). Without the
sensor you can still enter steps by hand or use Health Connect.

## Build

Requirements: JDK 17, Android SDK with platform `37.2` and build-tools `36.0.0`.

```bash
./gradlew assembleDebug            # app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest        # 169 unit and JVM integration tests
./gradlew lintDebug                # Android lint
./gradlew assembleRelease bundleRelease
```

Details, signing and the device test procedure: [docs/BUILD_AND_TEST.md](docs/BUILD_AND_TEST.md).

## Documentation

- [Architecture](docs/ARCHITECTURE.md): how step counting works and why there is no always-on service
- [Database](docs/DATABASE.md): tables, migrations and data rules
- [Google Drive setup](docs/GOOGLE_CALENDAR_SETUP.md) (only for Drive backup; Calendar needs no setup)
- [Health Connect setup](docs/HEALTH_CONNECT_SETUP.md)
- [Privacy policy draft](docs/PRIVACY.md)
- [Source audit](docs/AUDIT.md) and [implementation report](docs/IMPLEMENTATION_REPORT.md)
- [Device test plan including the 24-hour battery test](docs/DEVICE_TEST_PLAN.md)
- [Changelog](CHANGELOG.md)

## Limitations that cannot be removed

- Android only reports steps since the last reboot. When no reading is taken for a while, steps are split by time
  across midnight and marked as estimates, never invented. Steps taken between the last reading before a reboot and the
  reboot itself are lost.
- Background timing is approximate (Doze, battery optimisation). Some manufacturers limit background work more
  strictly; see the device notes in the test plan.
- Distance, calories and active minutes are estimates computed from steps, height and weight.

## License

MIT. See [LICENSE](LICENSE).
