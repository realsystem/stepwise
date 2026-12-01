# Google Calendar and Drive setup

Calendar sync and Drive backup need a Google Cloud OAuth client. Nothing about this ships in the repository: **there is
no client secret in the app and none must be committed.** Authorization uses the Android client type, which is matched
by package name and signing certificate, so no secret is needed.

Without this setup the app works normally; "Connect Google Calendar" will report that it could not connect.

## One-time configuration

1. Open the Google Cloud console and create or choose a project.
2. **APIs and services > Library**: enable *Google Calendar API* (and *Google Drive API* if you want Drive backup).
3. **OAuth consent screen**: choose *External*, fill in the app name (Stepwise) and your email, and add these scopes:
   - `https://www.googleapis.com/auth/calendar.events`
   - `https://www.googleapis.com/auth/calendar.calendarlist.readonly`
   - `https://www.googleapis.com/auth/drive.appdata` (only for Drive backup)

   While the app is in *Testing* status, add your Google account as a test user. (Calendar scopes are sensitive, so
   publishing to everyone needs Google's verification; for personal use, Testing is enough, with refresh limited to 7 days
   by Google for testing apps.)
4. **Credentials > Create credentials > OAuth client ID > Android**:
   - Package name: `app.stepwise`
   - SHA-1 certificate fingerprint of the key that signs your APK.
5. Repeat step 4 for each signing key you use (debug and release have different fingerprints).

Get the SHA-1:

```bash
# debug key
keytool -list -v -keystore ~/.android/debug.keystore -alias androiddebugkey -storepass android -keypass android
# your release key
keytool -list -v -keystore path/to/release.jks -alias your_alias
```

## Using it

Open the **Calendar** tab, tap *Connect Google Calendar*, approve the consent screen, choose the calendar, then switch on
automatic sync and/or reminders. *Sync history* writes events for all past days.

## Network connections

The only hosts the app contacts are `www.googleapis.com` (Calendar v3 and Drive v3) and the Google Play services
authorization service on the device. Both are used only after you connect them.

## Troubleshooting

| Message | Likely cause |
|---|---|
| "Could not connect ... 10" or `DEVELOPER_ERROR` | SHA-1 or package name in the OAuth client does not match the installed APK |
| Consent screen says the app is not verified | Normal in Testing status; add yourself as a test user |
| 403 `accessNotConfigured` | Calendar API is not enabled in the project |
| "Google access has expired" in the app | Token revoked or expired; tap *Connect again* |
