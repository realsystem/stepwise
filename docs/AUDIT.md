# Source audit (Phase 1)

## Finding

The repository `realsystem/stepwise` was **empty** (no commits, no files) when work started on 2026-11-30. There was no
existing code to audit, so the compilation, dependency, deprecation, sensor accounting, permission, database and
security checks in the brief had nothing to run against. The project was therefore built from scratch, following the
brief, with the existing user project `unode` used only as a reference for known-good, current versions of the Android
Gradle plugin, Kotlin and Compose.

## Build environment

The machine had no JDK or Android SDK. Installed for this work: Temurin JDK 17, Android command-line tools, platform
`37.2`, build-tools `36.0.0`, platform-tools. Java did not trust this PC's certificate chain, so the Gradle and SDK
manager runs use `-Djavax.net.ssl.trustStoreType=WINDOWS-ROOT` (the Windows certificate store). That is an environment
setting, not part of the project.

## Decisions made instead of audit fixes

| Topic | Decision | Reason |
|---|---|---|
| Foreground service | Not used | The step counter keeps counting without the app; a permanent notification and a running service would only cost battery |
| Exact alarms | Not used | Summaries do not need second accuracy; avoids a restricted permission |
| Charts | Vico 3.4.0 (compose-m3) | Actively maintained Compose chart library |
| Calendar client | OkHttp REST, not the Google API client library | Fewer dependencies and a testable base URL; same endpoints |
| Authorization | Google Identity Services `AuthorizationClient` | The old GoogleSignIn scope flow is deprecated |
| Settings storage | Room (`app_settings`) | Required entity list includes AppSettings; one store for backup and restore |
| DataStore | Not used | Settings live in Room, so one store covers backup and restore |
| Version catalog | AGP 9.5.3, Kotlin 2.4.10, Compose BOM 2026.11.01, Room 2.8.5, Hilt 2.60.1, WorkManager 2.12.0 | Verified to build together |

## Security review of the finished code

- No client secrets or keys in the repository; `.gitignore` excludes keystores and `keystore.properties`.
- Access tokens are never persisted or logged.
- `allowBackup=false`, empty data-extraction rules, cleartext traffic disabled.
- Exported components: the launcher activity, the boot/time receiver (reacts only by taking a reading and re-creating
  schedules, so a spoofed broadcast has no effect beyond that), the widget receiver and the Health Connect rationale
  entries. No content providers.
- Imports and restores validate schema version, checksum, dates and value ranges before changing anything.
