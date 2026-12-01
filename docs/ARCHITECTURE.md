# Architecture

Kotlin, Jetpack Compose (Material 3), MVVM with a small domain layer, Room, Hilt, WorkManager, Glance. Single module `app`.

```
app.stepwise
  domain/      pure Kotlin: StepAccountant, goals, statistics, streaks, records, source rules, notification logic
  data/        Room (db/), StepRepository, import/export (Transfer.kt), clock
  platform/    sensor reader, collector, notifier, widget updater
  work/        WorkManager workers, scheduler, boot/time receiver
  calendar/    Google Calendar REST client, event builder, sync engine
  google/      Google Identity Services authorization
  health/      Health Connect gateway and sync
  backup/      backup service, folder store, Drive store
  widget/      Glance widget
  ui/          screens and view models
```

The domain and calendar packages have no Android dependency in their logic, which is why most of it is covered by plain
unit tests. `StepRepository` is the only writer of step data.

## Step counting

Android's `TYPE_STEP_COUNTER` reports steps **since the last reboot**, not per day. Stepwise never treats that number
as a daily total.

1. A reading is `(cumulative, timestamp, bootId, bootTime)`. `bootId` is `Settings.Global.BOOT_COUNT`.
2. `StepAccountant.process(state, sample, zone)` compares a reading with the last stored one and returns the steps to
   credit to each local day:
   - first reading: stored as a **baseline**, no steps credited (steps before tracking are not invented)
   - same boot, larger value: the difference is credited
   - same value: no change (duplicate), only the timestamp moves
   - different boot id (reboot): the new value is "steps since boot" and is credited between the boot time and now
   - smaller value within one boot (counter reset): treated like a reboot
   - negative value or older timestamp: rejected, nothing changes
3. If the interval between two readings crosses local midnight, the steps are split in proportion to the time spent in
   each day (23-hour and 25-hour DST days are handled with real instants). These credits are stored as
   `estimatedSteps` and shown to the user as estimates.
4. `StepRepository.recordSample` stores the raw sample, updates the daily rows and moves the baseline in one
   transaction. Replaying the same sample is harmless (unique index plus zero difference).

What is *not* possible, and is documented rather than hidden:
- Steps between the last reading before a reboot and the reboot itself are lost.
- If no reading happens for hours, the split across midnight assumes even walking.

### When readings are taken (no always-on service)

The step counter is a hardware sensor that keeps counting while the app is not running, so nothing needs to run
continuously. A reading is taken:

| Trigger | Mechanism |
|---|---|
| About every 15 minutes | `PeriodicWorkRequest` (WorkManager minimum, survives reboot) |
| Just after local midnight | inexact alarm (`setAndAllowWhileIdle`, no exact-alarm permission) so the day boundary is close |
| Boot, app update, time, time-zone or date change | `SystemEventReceiver` re-creates schedules and takes a reading |
| App visible | live listener, so the dashboard counts in real time |

A foreground service was rejected: it would show a permanent notification and drain battery for no gain, because the
sensor already counts for us. The cost is that background timing is approximate under Doze, which is why steps are
always derived from the cumulative counter and not from "how many events I received".

`TYPE_STEP_DETECTOR` is only reported on the sensor health card; it is never counted (that would double count).

### Sensor health

`SensorHealthEvaluator` reports OK, no recent readings (more than 3 hours), permission missing, no sensor, tracking off,
error, or starting. The Today screen shows it, and the "Sensor collection warning" notification uses it.

## Statistics

All statistics are computed from the persisted `daily_activity` rows (`Stats`, `Periods`, `Streaks`, `Records`). The
sensor counter is never used for history. A day without a row is "no data", never zero: it is excluded from averages and
shown as `missing days`; it also breaks a streak.

## Sources and Health Connect

`SourceReconciler` picks **exactly one** source per day (sensor only, Health Connect only, or preferred with fallback)
and then applies the manual adjustment. Stepwise only *reads* Health Connect and never writes steps to it, so its own
data cannot return as a second copy. The aggregate API already merges overlapping apps using the user's priority list.

## Notifications

`WorkScheduler.scheduleNotification` computes the next trigger (`NextTrigger`) and enqueues a unique one-time work with
that delay; `NotificationWorker` posts and always schedules the next one. WorkManager is deferrable, so times are
approximate (documented in the UI). Exact alarms are not used: a step summary does not need them, and they would require
a permission that Google Play restricts. Duplicates are prevented by a per-type `lastSentKey` stored in Room.

## Google Calendar

REST over OkHttp. Idempotency comes from **deterministic event ids** (`stpd<yyyymmdd>`, base32hex-safe) plus a content
hash in `calendar_sync`:

- unchanged content: nothing is sent
- known event: `PATCH`; a 404/410 or a `cancelled` status marks it deleted by the user (not recreated automatically)
- unknown event: `POST`; `409` (the id already exists, for example after a lost response) becomes a `PUT`
- 401: one silent token refresh and retry, then "reconnect" state
- 5xx, 429, rate-limit 403, network errors: stay pending, WorkManager retries with exponential backoff

## Backup

Written as `*.tmp`, read back, checksum and structure verified, then renamed to `stepwise-yyyyMMdd-HHmmss.json`.
Interrupted runs leave only a temp file, which restore ignores and the next run deletes. The newest N backups are kept.
Drive uses the hidden app-data folder with the same steps.
