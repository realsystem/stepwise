# Changelog

## 0.1.0 (unreleased)

First complete version.

- Step engine: cumulative `TYPE_STEP_COUNTER` readings become per-day totals; reboot, reset, duplicate, out-of-order,
  midnight, time-zone and DST cases covered by tests.
- Room database (schema version 1, schema exported) with a repository that changes related tables in one transaction.
- Today, Statistics, Calendar, Reminders and Settings screens (Material 3, light/dark/system, phone and tablet).
- Goals with history (a goal change never rewrites earlier days) and per-weekday goals.
- Nine notification types scheduled with WorkManager; duplicates suppressed.
- Google Calendar: idempotent daily events and recurring reminder events, retry with backoff, token refresh, deleted
  event detection.
- Health Connect read-only source with a one-source-per-day rule.
- CSV and JSON export, import with preview, verified backups to a folder or Google Drive, restore.
- Jetpack Glance widget backed by the database.
- 169 automated tests (unit, Robolectric integration, Compose UI smoke tests), 4 device tests (compiled only).
