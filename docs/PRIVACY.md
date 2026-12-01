# Privacy policy (draft)

This is a draft for the developer to review and adapt before publishing the app. It describes what the code does.

**Stepwise keeps your data on your device.**

## What is stored

Daily step counts, distance and active-minute estimates, goals, manual corrections, reminder settings, and your height
and weight (used only to estimate distance and calories). Everything is stored in the app's private database on the
phone. There is no account, no advertising, no analytics and no tracking.

## What the app can access and why

| Permission | Why |
|---|---|
| Physical activity (`ACTIVITY_RECOGNITION`) | Android requires it to read the step counter. Location is never used |
| Notifications (`POST_NOTIFICATIONS`) | Goal, progress and summary notifications. Optional |
| Run at startup (`RECEIVE_BOOT_COMPLETED`) | Restart step collection after a reboot |
| Internet (`INTERNET`) | Only for the optional Google Calendar, Google Drive and Health Connect features. Basic tracking is fully offline |
| Health Connect read steps (`READ_STEPS`) | Optional, read-only |

## Network connections

None unless you turn a feature on. When you do:
- `www.googleapis.com`: Google Calendar API (create and update events with your step summary) and Google Drive API
  (upload backups to the hidden app-data folder).
- Google Play services on the device handle the Google sign-in and authorization screens.

Nothing is sent to the developer or to any third party. Access tokens are kept in memory only and are not written to
disk. Only the minimum scopes are requested (`calendar.events`, `calendar.calendarlist.readonly`, `drive.appdata`).

## Backups and exports

Exports and backups are files you choose the location of. Cloud auto-backup of the app's data is disabled
(`allowBackup=false` and empty data-extraction rules), so the database is not copied to Google without your action.

## Your control

- Turn off tracking, notifications, Calendar, Health Connect or Drive backup at any time in the app.
- *Disconnect* in the Calendar tab revokes the Google authorization. Events already created stay in your calendar until
  you delete them there.
- *Delete all data* in Settings removes every record from the device. Uninstalling the app removes the database.
- The app does not log step counts, tokens or account details.
