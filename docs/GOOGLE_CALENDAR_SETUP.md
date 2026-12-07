# Google Drive setup (and the old Google Calendar sign-in)

> **Calendar no longer needs any of this.** From version 0.2.0-dev the Calendar tab writes into a calendar on the phone
> through the Android Calendar Provider. It asks only for the Calendar permission; there is no Google sign-in, no Cloud
> project and no OAuth client for it. If the calendar belongs to a Google account, Google Calendar shows the events through
> the phone's normal account sync. This page now applies **only to the optional Google Drive backup**. Ignore the
> Calendar API, the Calendar scopes and the "Connect Google Calendar" mentions below.


Calendar sync and Drive backup need a Google Cloud OAuth client. Nothing about this ships in the repository: **there is
no client secret in the app and none must be committed.** Authorization uses the Android client type, which is matched
by package name and signing certificate, so no secret is needed.

Without this setup the app works normally; "Connect Google Calendar" will report that it could not connect.

You need to do this once, for your own Google Cloud project, and again only if you change the signing key. It takes
about 10 minutes and costs nothing. The steps below match the console layout called **Google Auth Platform** (the old
single "OAuth consent screen" page was split into several pages).

## What you need

| Item | Value |
|---|---|
| Package name | `app.stepwise` |
| SHA-1 fingerprint | of the key that signed the APK you installed (see [step 5](#5-get-the-sha-1-fingerprint)) |
| Calendar scopes | `https://www.googleapis.com/auth/calendar.events` and `https://www.googleapis.com/auth/calendar.calendarlist.readonly` |
| Drive scope (optional) | `https://www.googleapis.com/auth/drive.appdata` (backup only; the app can see only its own hidden folder) |

## 1. Create or choose a project

Open <https://console.cloud.google.com/projectcreate>, create a project (for example "Stepwise"), and make sure it is
selected in the project picker at the top of the console. Every later step must be done in this same project.

## 2. Enable the APIs

Open **APIs & Services > Library** (<https://console.cloud.google.com/apis/library>) and enable:

- **Google Calendar API**
- **Google Drive API** (only if you want Drive backup)

Enable them before adding scopes in step 3. Without the API enabled you get a 403 `accessNotConfigured` error later.

## 3. Configure Google Auth Platform

Open <https://console.cloud.google.com/auth/overview>. If it says *Google Auth Platform not configured yet*, click
**Get started** and fill in:

1. **App information**: app name `Stepwise`, and your email as the support email.
2. **Audience**: choose **External**.
3. **Contact information**: your email.
4. Accept the policy and click **Create**.

Then, in the left sidebar:

### Data Access (the scopes)

1. Open **Data Access** (<https://console.cloud.google.com/auth/scopes>) and click **Add or remove scopes**.
2. Tick the scopes if they are listed. If not, scroll to **Manually add scopes** at the bottom of the panel, paste the
   scopes from the table above, one per line, click **Add to table**, then **Update**.
3. Click **Save** at the bottom of the page. The scopes should now appear under *Sensitive scopes*.

If you do not want Drive backup, leave `drive.appdata` out.

### Audience (test users)

1. Open **Audience** (<https://console.cloud.google.com/auth/audience>). Leave **Publishing status** on **Testing**.
2. Under **Test users** click **Add users** and add the Google account you will connect in the app.

Without this, Google shows "Access blocked" when you connect. Calendar scopes are sensitive, so publishing to everyone
needs Google's verification. For personal use, Testing is enough, with one limit: **Google expires authorizations for
Testing apps after 7 days**, and the app will then ask you to connect again.

## 4. Create the Android OAuth client

1. Open **Clients** (<https://console.cloud.google.com/auth/clients>) and click **Create client**.
2. **Application type**: **Android**.
3. **Name**: anything, for example `Stepwise release`.
4. **Package name**: `app.stepwise`.
5. **SHA-1 certificate fingerprint**: paste the value from step 5.
6. Leave the Play Console option off and click **Create**.

Google allows one fingerprint per client. If you use more than one signing key (debug build and release build, or
a Play-signed build), **create one Android client per key**, each with package `app.stepwise`. They can all be in the
same project. The app does not need any client ID, so nothing is copied back into it.

Changes can take a few minutes (occasionally up to an hour) to take effect.

## 5. Get the SHA-1 fingerprint

The fingerprint must belong to the exact key that signed the APK on your phone. A debug APK and a release APK have
different fingerprints.

```bash
# release key (use the file and alias from your keystore.properties)
keytool -list -v -keystore path/to/release.jks -alias your_alias

# debug key (created by Android Studio or Gradle on first debug build)
keytool -list -v -keystore ~/.android/debug.keystore -alias androiddebugkey -storepass android -keypass android
```

On Windows PowerShell use `$env:USERPROFILE\.android\debug.keystore` for the debug path. Copy the line that starts with
`SHA1:` (twenty pairs of hex digits separated by colons). You can also read it from an APK without the keystore:

```bash
apksigner verify --print-certs app-release.apk
```

and use the `SHA-1 digest` value. `apksigner` prints it without colons; the console expects the colon form, so prefer
the `keytool` output when you have the keystore.

The fingerprint is public information. The keystore file and its passwords are not: never share or commit them.

If you publish through Google Play with *Play App Signing*, Google re-signs the app. Use the **App signing key**
SHA-1 from Play Console > *Test and release* > *App integrity* instead (and add the upload key too if you also install
builds signed with it).

## Using it

Open the **Calendar** tab, tap *Connect Google Calendar*, pick your account, and approve the consent screen. In Testing
mode Google shows "Google hasn't verified this app": tap **Advanced > Go to Stepwise (unsafe)** and continue. This is
expected for your own project. Then choose the calendar, and switch on automatic sync and/or reminders. *Sync history*
writes events for all past days.

For Drive backup, use *Settings > Backup* and choose Google Drive. The backup is stored in a hidden app folder that
only Stepwise can read.

## Network connections

The only hosts the app contacts are `www.googleapis.com` (Calendar v3 and Drive v3) and the Google Play services
authorization service on the device. Both are used only after you connect them. Access tokens are never stored.

## Troubleshooting

| Message | Likely cause and fix |
|---|---|
| "Could not connect ... 10" or `DEVELOPER_ERROR` | The package name or SHA-1 in the OAuth client does not match the installed APK. Check that you used the fingerprint of the key that actually signed it (a debug APK needs the debug key), then wait a few minutes after saving |
| "Access blocked" or `access_denied` at the consent screen | Your account is not in **Audience > Test users**, or the publishing status is not Testing |
| "Google hasn't verified this app" | Normal for your own project in Testing. Tap **Advanced** and continue |
| 403 `accessNotConfigured` or "API has not been used in project" | Calendar API (or Drive API) is not enabled in the project; do step 2 and wait a minute |
| Consent screen does not list Calendar access, or the scope is rejected | The scope is missing from **Data Access**; add it (step 3) and save |
| "Google access has expired" in the app | The authorization was revoked, or the 7-day Testing limit passed. Tap *Connect again* |
| Works on the debug build but not on the release build (or the other way round) | Each signing key needs its own Android client (step 4) |
| After switching phones or reinstalling with a different key | Add the new key's SHA-1 as another Android client |
