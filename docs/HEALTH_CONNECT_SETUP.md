# Health Connect setup

Health Connect is optional. Stepwise **reads** daily step totals; it never writes to Health Connect.

## Requirements

- Android 14 and newer: Health Connect is part of the system.
- Android 10 to 13: install *Health Connect* from Google Play.
- The manifest declares `android.permission.health.READ_STEPS`, a `queries` entry for `com.google.android.apps.healthdata`,
  the rationale activity (`androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE`) and, for Android 14+, the
  `VIEW_PERMISSION_USAGE` alias. No other configuration is required.

## Using it

1. Settings > Step source > *Allow reading steps* (shown when Health Connect is available).
2. Choose the source rule:
   - **Phone sensor only** (default): Health Connect values are stored but not used for totals.
   - **Health Connect only**: totals come from Health Connect; sensor steps are kept but not used.
   - **Preferred with fallback**: use the preferred source for a day when it has data, otherwise the other one.

Stepwise never adds the two. Health Connect's own aggregate API already removes overlap between the apps that write
steps (using your priority list in Health Connect), and Stepwise then uses exactly one total per day.

## Behaviour to know

- Recent history only: Health Connect shares about 30 days of data from the time permission is granted. Stepwise syncs
  the last 30 days every hour and when you tap *Sync now*.
- The apps that contributed are listed under *Data from* (source attribution).
- If you revoke the permission in Health Connect, the next sync detects it, turns the option off and leaves existing data
  untouched.
- A day Health Connect has no data for stays "unknown" for that source; it is not written as zero.
