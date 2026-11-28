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

## Sync with the RustyMaps desktop app (WiFi)
1. On the computer: open RustyMaps, press **Layers**, tick **Phone sync**, then **Pair a phone**. It shows a code.
2. On the phone: tap **Set up sync with computer**. It finds the computer by itself (or ask for its address),
   then type the code.
3. After that, each day's KML is sent whenever it changes and the phone is on WiFi (at most every 3 minutes),
   and **Sync now** sends it straight away. The computer keeps one copy per day and replaces it with newer ones.

Files are signed with a key both sides make from the code, so only a paired phone can add tracks. They are not
encrypted: use it on your own WiFi. The protocol is described at the top of `phonesync.rs` in the RustyMaps repo.

## Not done yet
Flying and other modes, restart after reboot, street names on the desktop.
**For now a flight can be paused as "still" or "no signal".**

## Signing
Without `signing/test.keystore`, each GitHub build has a different key, so uninstall the old
version before installing a new one. Your data folder is kept; pick it again afterwards.

## Tests
`sh tests/run.sh`
