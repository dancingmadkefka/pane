# Pane phone widget

An Android home-screen widget that mirrors the Pane tray's provider cards. It uses the rack skin: dark by default, and light when the phone is in light mode.

```
Pane (Windows)  Settings → Share usage on local network
   └─ GET http://<pc>:6737/v1/usage   read-only, bearer token
        └─ android/                    widget; tries each configured address in order
```

Pane serves its usage JSON over plain HTTP once you turn on **Share usage on local network**. Reach the PC over your LAN, or over a VPN such as Tailscale when away from home. Don't expose the port to the internet.

## Install

Requires Android 12 or later.

1. Build the APK (see [Building](#building)) and install it:
   ```sh
   adb install -r android/app/build/outputs/apk/release/app-release.apk
   ```
2. On the PC, open Pane → **Settings** and turn on **Share usage on local network**. Pane shows the addresses it listens on and a token.
3. Open the **Pane** app on the phone, paste the address(es) and the token, and tap **Save**. The status line shows whether a test fetch worked.
4. Tap **Add widget to home screen**, or add **Pane usage** from the widget picker.

Enter one address per line, or separate them with commas. List the LAN address first and the VPN address second. `192.0.2.10`, `192.0.2.10:6737` and `http://192.0.2.10:6737/v1/usage` all mean the same thing: a missing port becomes 6737 and a missing path becomes `/v1/usage`. The widget remembers the last address that answered and tries it first.

The addresses and token are kept in the app's private storage and are excluded from backups and device transfers. Until they are set, the widget shows **Open Pane to connect**, and tapping it opens the app.

### Setting the connection over adb

Instead of typing on the phone, you can send the settings from a computer. The receiver is protected by the DUMP permission, so only `adb shell` can call it:

```sh
adb shell am broadcast --include-stopped-packages \
  -n io.github.dancingmadkefka.panewidget/.ProvisionReceiver \
  --es urls "192.0.2.10:6737,100.64.0.10:6737" \
  --es token "<token from Pane>"
```

Either extra can be left out to keep its saved value. The broadcast result shows what was saved; the token itself is never logged or echoed.

## Behaviour

- Refreshes every 15 minutes through WorkManager, whenever a network is available. While the phone sleeps (Doze), Android may batch or delay runs.
- Tap the **Pane** logo to open the app, and the rest of the top bar to refresh. Tap the cards to switch between used and remaining, as clicking a percentage does in the tray.
- The app has a live preview and sets how each provider is drawn: order, **Full** / **Compact** / **Minimal** / **Hide**, and width (**Auto** / **Wide** / **Half**). Providers left on the defaults shrink to compact or minimal cards when the widget is too small.
- Tap a provider's name in the app to give its account a nickname. It stays on the phone. Over adb: `--es nickname "codex=alex"` with the `ProvisionReceiver` command above.
- **Forecast from** picks what the 🔥 warnings are based on: the last 6 hours, 24 hours or 3 days, the average since the reset, or **Smart**. Pane on the PC measures these rates and sends them as `burnRates`, so the phone keeps no history. Without a rate the widget uses the average and marks it `(avg)`.
- The pace tick, 🔥 limit warning and "Not started" rule follow `computePace` / `renderMetric` in `src/main.ts`. The tick is always shown.
- Errors in the top bar: *Token rejected* (HTTP 401), *Pane unavailable* (502/503), *PC unreachable* (no connection) and *Unexpected response* (the reply was not usage JSON).

## Building

Building needs a JDK 17+ and the Android SDK (`ANDROID_HOME`, or `sdk.dir` in an untracked `android/local.properties`).

```sh
cd android
./gradlew assembleRelease          # signed with the local debug key, for sideloading
./gradlew testReleaseUnitTest      # JVM unit tests for parsing, pace, formatting and addresses
```

Provider icons are generated from `src/assets/providers` by `tools/gen_icons.py`. Rerun it from `phone/` when the icons change:

```sh
python tools/gen_icons.py ../src/assets/providers android/app/src/main/java/io/github/dancingmadkefka/panewidget/ProviderIcons.kt
```

## Previews without unlocking the phone

`PreviewReceiver` renders PNGs into the app's external files folder. It is also protected by the DUMP permission:

```sh
adb shell am broadcast -n io.github.dancingmadkefka.panewidget/.PreviewReceiver --es sizes 380x430,380x210 [--ez light true] [--ez refresh true]
adb pull /sdcard/Android/data/io.github.dancingmadkefka.panewidget/files/preview/
```

The app itself previews other sizes with `adb shell am start -n io.github.dancingmadkefka.panewidget/.MainActivity --ef w 380 --ef h 210`.
