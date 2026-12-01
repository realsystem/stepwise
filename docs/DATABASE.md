# Database

Room, SQLite file `stepwise.db`, **schema version 1**. The schema is exported to `app/schemas/` on every build and is
committed. `MigrationPolicyTest` fails if the version is raised without a migration and an exported schema, and if
`fallbackToDestructiveMigration` is ever added. Add each future change to `StepwiseDatabase.MIGRATIONS`.

| Table | Purpose |
|---|---|
| `daily_activity` | One row per local day with data (primary key `epochDay`): `sensorSteps`, `estimatedSteps`, `sensorTracked`, `healthConnectSteps`, `manualAdjustment`, resolved `totalSteps`, `distanceMeters`, `activeMinutes`, `dailyGoal`, `goalReached`, `dataSource`, `lastUpdate` |
| `step_sample` | Raw counter readings (`cumulative`, `timestampMs`, `bootId`, `source`, `metadata`). Unique on (`bootId`, `cumulative`, `timestampMs`). Pruned after 30 days; daily rows are permanent |
| `collection_state` | Single row: last baseline, tracking flag, sensor availability, last reading, last error |
| `activity_goal` | Goal history: valid from `effectiveFromEpochDay`, default, seven weekday values, optional minimum |
| `manual_correction` | Every manual change with delta, resulting adjustment, note, time |
| `notification_settings` | Per type: enabled, time, `lastSentKey` (duplicate guard) |
| `app_settings` | Single row: units, theme, height and weight, source strategy, thresholds, backup settings, Health Connect flags |
| `calendar_account` | Connected calendar, auto-sync flags, "needs reauthorization" |
| `calendar_sync` | Per calendar item (`day:<epochDay>`, `reminder:<type>`): event id, content hash, status, attempts, error |
| `calendar_reminder` | Reminder events the user configured |
| `personal_record` | Best day, week, month and longest streak, recomputed from the daily rows |
| `backup_metadata` | Each backup attempt: time, destination, size, checksum, status, error |

Rules:
- Related changes run in a transaction (`StepRepository` uses `withTransaction`).
- `epochDay` is the primary key of the daily table, so range queries over many years use the primary key index.
- A missing daily row means no data. Statistics never turn it into zero.
- Changing the goal creates a new `activity_goal` row from today; earlier `daily_activity.dailyGoal` values stay.
- Estimates (distance, active minutes) are stored with the day but are derived from steps and body data; "recompute"
  recalculates them after settings change.
- "Delete all data" clears every table.
