# Device test plan

None of this has been executed yet: the development PC has hardware virtualization disabled (no emulator) and no phone
was connected. Run these on a real phone before trusting the app. Use Android 10, a current release, and at least one
phone from a manufacturer with aggressive battery management (Xiaomi, Samsung, OnePlus, Huawei).

## 1. First run

1. Install `app-debug.apk`; open the app. Expect the permission card on Today.
2. Allow Physical activity and Notifications. Expect tracking *On* and sensor health *Working* within about a minute.
3. Walk 100 steps with the app open. Expect the count to rise within a few seconds.
4. Close the app, walk 200 steps, wait 20 minutes, open it. Expect the extra steps to be included.

## 2. Step accounting

| Case | Procedure | Expected |
|---|---|---|
| Reboot | Walk, reboot the phone, walk again, open the app | Steps after reboot are added; total never drops |
| Midnight | Leave the phone walking-active across 00:00 (or change the clock) | Steps split across both days; the split part is labelled estimated |
| Time zone | Change the time zone, walk | Steps belong to the new local day |
| Force stop | Settings > Apps > Stepwise > Force stop, walk, reopen the app | Steps walked meanwhile are counted after reopening (the counter keeps running, but background jobs stay stopped until the app is opened) |
| Doze | Leave the phone idle overnight | Morning count includes overnight steps; health may show *No recent readings* if the OS blocked jobs |

## 3. 24-hour battery test

1. Reset battery stats baseline (note the battery percentage and *Settings > Battery > Battery usage* for Stepwise).
2. Install, grant permissions, use the phone normally for 24 hours with Stepwise in the background and the widget placed.
3. Record: battery usage share for Stepwise, number of readings (`adb shell dumpsys jobscheduler | findstr stepwise`) and
   whether the 15-minute readings continued while the screen was off.
4. Optional precise measurement: `adb shell dumpsys batterystats --reset` before, `adb bugreport` after, and open it in
   Battery Historian.

Expected: Stepwise below 1% of battery over 24 hours; no wake locks held for long; no network traffic unless Calendar,
Drive or Health Connect is on (`adb shell dumpsys netstats`).

Record the result and the device in the table below.

| Device | Android | Battery share (24 h) | Readings continued with screen off | Notes |
|---|---|---|---|---|
| | | | | |

## 4. Integrations

- **Notifications**: set each type's time a few minutes ahead and confirm delivery once, not twice.
- **Calendar**: follow [GOOGLE_CALENDAR_SETUP.md](GOOGLE_CALENDAR_SETUP.md); sync today, change steps, sync again (event updated,
  not duplicated); delete the event in Google Calendar and sync again (reported as deleted, not recreated).
- **Health Connect**: grant, sync, switch source rules, revoke in Health Connect and confirm Stepwise notices.
- **Backup**: choose a folder, back up now, delete app data, restore. Check that a backup interrupted by removing storage
  does not appear as a restorable file.
- **Widget**: add it, confirm it matches Today, resize it, switch the system theme.
- **Layout**: check a tablet or landscape, large font size (Settings > Display), and TalkBack on Today.

## 5. Known device-specific limits

- Some vendors stop periodic jobs for apps that are "not recently used". Allow *Unrestricted* battery use for Stepwise and
  see <https://dontkillmyapp.com> for the vendor steps. Steps are still counted by the hardware; only the time at which
  they are noticed is delayed.
- Phones without a step counter sensor can only use manual entry or Health Connect.
