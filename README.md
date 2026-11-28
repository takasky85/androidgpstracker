# GPS Tracker

A small personal GPS logger for Android 8 and later. No map, no libraries, no Google Play Services.

## Get the APK
1. Open the **Actions** tab on GitHub and click the newest **Build APK** run.
2. Download the file under **Artifacts** (sign in to GitHub first) and unzip it.
3. Install the APK on the phone, allowing installs from that app if asked.

## First run
1. Tap **Start** and allow **precise** location and notifications.
2. Create or pick a folder such as `Documents/GPSTracker`. Tap Start again.
3. Tap **Allow unrestricted battery**.

## Files in the data folder
| File | What it is |
|---|---|
| `raw-YYYY-MM-DD.csv` | Every fix and event. Only ever added to. |
| `YYYY-MM-DD.kml` | The day's track, rebuilt from the raw log. |
| `settings.properties` | Settings. |
| `app-log.txt` | Errors and crash reports. |

## How it saves battery
- While moving: one fix every 5 s (selectable), delivered in one-minute batches on Android 12+.
- After 3 minutes still, or 5 minutes without a usable signal: GPS off.
  The motion sensor wakes it, with a check about every 5 minutes (Android may delay this).

## Not done yet
Flying and other modes, restart after reboot, Wi-Fi sync, street names on the desktop.
**For now a flight can be paused as "still" or "no signal".**

## Signing
Without `signing/test.keystore`, each GitHub build has a different key, so uninstall the old
version before installing a new one. Your data folder is kept; pick it again afterwards.

## Tests
`sh tests/run.sh`
