# HeartMon

Records heart rate from a Galaxy Watch to an Android phone, with a detailed timeline and a small live overlay for the PC.

```
Watch  --Bluetooth, one batch per 1, 5 or 30 s-->  Phone (stores, serves)  --Wi-Fi-->  PC overlay / browser
```

- `android/wear`: watch app. The sensor hub measures while the watch CPU sleeps. It keeps readings until the phone confirms them.
- `android/phone`: phone app. SQLite storage, a small web server, and the timeline page (`src/main/assets/index.html`), which the PC browser shows too.
- `android/shared`: message format used by both.
- `pc`: Windows overlay (.NET 10, no packages).

## Install

Build with `.\build.ps1`; results land in `dist\`.

**Phone:** turn on USB debugging, connect it, then `adb -d install -r dist\heartmon-phone.apk`

**Watch:** Settings > About watch > Software information, tap Software version until developer mode is on. Then Developer options > Wireless debugging > Pair new device, and use the addresses it shows:

```
adb pair <watch-ip>:<pairing-port>
adb connect <watch-ip>:<port>
adb -s <watch-ip>:<port> install -r dist\heartmon-watch.apk
```

Then allow the watch app to update itself; most watches have no settings page for this:

```
adb -s <watch-ip>:<port> shell appops set heartmon.app REQUEST_INSTALL_PACKAGES allow
```

Turn wireless debugging off afterwards; it drains the watch.

**First start:** open HeartMon on the phone and allow unrestricted battery use, otherwise Samsung pauses the live feed. Tap Start on the watch once and allow the sensor.

**PC:** run `dist\pc\HeartMon.exe` and enter the pairing code from the bottom of the phone app. It finds the phone in the same network by itself.

## Updates

Phone and watch look for a new GitHub release when you open the app and then show an Update button. Update both, since they share a message format.

To publish one: `.\release.ps1 1.2`. Releases must be signed with the same key (`%USERPROFILE%\.android\debug.keystore`), so keep a backup of that file and never commit it.

## Use

| | |
|---|---|
| Ctrl+Alt+M | Set a marker (lap, crash, boss fight). Map a wheel button to it with your wheel software. |
| Ctrl+Alt+H | Show or hide the overlay |
| Tray icon | Start/stop, move, size, background, open the timeline |
| Update rate | In the tray menu or the app settings: 1, 5 (default) or 30 seconds. Only how often data arrives changes; it always records one reading per second. |
| Timeline | Wheel or pinch zooms, drag moves, double-click adds a marker |
| Set as 0:00 | Counts time from a marker, to line up with a replay |

`settings.json` next to the exe changes the hotkeys or sets a fixed `Host`.

## Limits

- The overlay needs the game in borderless or windowed mode. Exclusive fullscreen would need hooking into the game, which anti-cheat can punish.
- Only one app can run a workout on the watch. Starting one in Samsung Health ends the recording.
- Wrist sensors lag real heart rate by some seconds, so look slightly after the moment.
- The phone-to-PC link is unencrypted and protected by the pairing code. Use it in your home network only.
- Zones are a rough guide from your resting and maximum heart rate, not medical advice.
- Uninstalling the phone app deletes the recordings. Export CSV from the PC browser first.

## Try it without a watch

`gradlew :phone:testDebugUnitTest --tests *demo -Ddemo=30` in `android` serves made-up data for 30 minutes; the code is in `phone/build/demo-code.txt`.
