# HeartMon

Records heart rate from a Galaxy Watch to an Android phone, with a detailed timeline and a small live overlay for the PC.

```
Watch  --Bluetooth, one batch per 1, 5 or 30 s while someone watches-->  Phone (stores, serves)  --Wi-Fi-->  PC overlay / browser
```

- `android/wear`: watch app. The sensor hub measures while the watch CPU sleeps. It keeps readings until the phone confirms them.
- `android/phone`: phone app. SQLite storage, a small web server, and the timeline page (`src/main/assets/index.html`), which the PC browser shows too.
- `android/shared`: message format used by both.
- `pc`: Windows overlay (.NET 10, no packages).

## Install

You need a Wear OS watch (Wear OS 4 or newer) paired with an Android phone (Android 9 or newer), and a Windows PC. The app was made for a Galaxy Watch 7 and a Galaxy S10+. Menu names can differ slightly on other devices.

You only do this once. Later versions install from inside the apps.

### 1. Get the files

1. Download `heartmon-phone.apk` and `heartmon-watch.apk` from the [latest release](https://github.com/BassGaming/HeartMon/releases/latest).
2. Install adb, Google's tool for installing apps from a PC. Run this, then open a **new** terminal window:

   ```
   winget install Google.PlatformTools
   ```

3. In the terminal, go to the folder with the two files, for example:

   ```
   cd %USERPROFILE%\Downloads
   ```

   In PowerShell, use `cd $HOME\Downloads`.

### 2. Turn on wireless debugging

The PC, phone and watch must be in the same Wi-Fi network.

| | Phone (Android 11 or newer) | Watch |
|---|---|---|
| Unlock developer options | Settings > About phone > Software information, tap **Build number** 7 times | Settings > About watch > Software information, tap **Software version** 7 times |
| Turn it on | Settings > Developer options > **Wireless debugging** | Settings > Developer options > **ADB debugging**, then **Wireless debugging** |

### 3. Install the phone app

1. On the phone, open **Wireless debugging** and tap **Pair device with pairing code**. It shows a 6-digit code and an address such as `192.168.1.20:37123`.
2. Pair with **that** address, then type the code when asked:

   ```
   adb pair 192.168.1.20:37123
   ```

3. Close the pairing window. The main Wireless debugging page shows a second address with a **different port**. Connect to that one:

   ```
   adb connect 192.168.1.20:41555
   ```

4. Install, using the same address as in step 3:

   ```
   adb -s 192.168.1.20:41555 install -r heartmon-phone.apk
   ```

   It should end with `Success`.

### 4. Install the watch app

Do the same on the watch, with the addresses the **watch** shows (**Wireless debugging > Pair new device**):

```
adb pair 192.168.1.30:38222
adb connect 192.168.1.30:40577
adb -s 192.168.1.30:40577 install -r heartmon-watch.apk
```

Then allow the watch app to install its own updates:

```
adb -s 192.168.1.30:40577 shell appops set heartmon.app REQUEST_INSTALL_PACKAGES allow
```

**Turn wireless debugging off on both devices when you are done.** It drains the battery.

### 5. First start

1. Open HeartMon on the phone and allow unrestricted battery use. Otherwise the phone may pause the live feed.
2. Open HeartMon on the watch, tap **Start** and allow the heart rate sensor.
3. Your heart rate appears on the watch, and a few seconds later on the phone.

### 6. PC overlay (optional)

The overlay is not part of the release, so you build it yourself. Install the [.NET 10 SDK](https://dotnet.microsoft.com/download), download this repository, and run this in its folder:

```
dotnet publish pc -c Release -o dist\pc
```

Start `dist\pc\HeartMon.exe` and enter the pairing code from the bottom of the phone app. It finds the phone in your network by itself.

Without the overlay, you can open the address shown at the bottom of the phone app in any browser on the PC.

### If something goes wrong

| Message or problem | What to do |
|---|---|
| `more than one device` or `more than one emulator` | Use `adb -s <ip>:<port> install ...` as shown above. `adb devices` lists what is connected. |
| `no devices found` | `adb -d` only finds USB devices. Over Wi-Fi, use `adb -s <ip>:<port>`. |
| `failed to connect` or `device not found` | The port changes whenever wireless debugging restarts. Look up the current one and run `adb connect` again. |
| `adb pair` fails | Use the address and code from the pairing window, and keep that window open. |
| Not sure which address is which device | `adb -s <ip>:<port> shell getprop ro.product.model` shows the model. |
| Phone file installed on the watch, or the other way round | Both apps share one ID, so just install the right file over it. |
| Overlay says "Phone not found" | Open HeartMon on the phone and check that both are in the same network. |

## Updates

Open HeartMon on the phone or watch. If there is a new version, an **Update** button appears: on the phone under **Settings and PC**, on the watch below **Start** while it is not recording. Update both, since they share a message format. The PC overlay is not updated this way.

The first time, the phone asks you to allow installs from HeartMon. Allow it, go back and tap **Update** again.

## Use

| | |
|---|---|
| Ctrl+Alt+M | Set a marker (lap, crash, boss fight). Map a wheel button to it with your wheel software. |
| Ctrl+Alt+H | Show or hide the overlay |
| Tray icon | Start/stop, move, size, background, open the timeline |
| Update rate | In the tray menu or the app settings: 1, 5 (default) or 30 seconds. Only how often data arrives changes; it always records one reading per second. |
| Battery | The update rate applies while the phone app, a browser tab or the PC overlay is open. Otherwise the watch sends its readings every few minutes and sleeps in between. Background tabs and a hidden overlay count as open too, so close them when you do not need them. |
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

## Build it yourself

`.\build.ps1` builds everything into `dist\`. It needs JDK 17, the Android SDK (set its path in `android\local.properties`) and the .NET 10 SDK.

`.\release.ps1 1.2` builds and publishes a version that the apps then offer as an update. Releases must be signed with the same key (`%USERPROFILE%\.android\debug.keystore`), so keep a backup of that file and never commit it. Apps you built yourself have your own key and cannot update from the releases here.

## Try it without a watch

`gradlew :phone:testDebugUnitTest --tests *demo -Ddemo=30` in `android` serves made-up data for 30 minutes; the code is in `phone/build/demo-code.txt`.
