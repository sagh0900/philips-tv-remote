# Philips TV Remote (Android)

A small, ad-free Android app that turns your phone into a remote for **Philips Android TVs**,
over your home Wi-Fi. Built when the physical remote died.

It works with **no Google account and no cloud service**, and it doesn't need USB/network
debugging on the TV.

## Features

- **Power on/off**, including switching the TV **on from standby**
- **Sources**: tap to show HDMI 1–4 shortcuts (direct switch) or the TV's own source list
- **Settings** (full Philips settings menu) and **Quick settings** (Philips "Frequent settings",
  e.g. picture style, Audio out, sleep timer)
- D-pad + OK, Back, Home, Options. **Hold OK** for the focused app's menu
- Volume, mute, channel up/down (hold to repeat), number pad, Info
- **Keyboard**: type on your phone, text appears in the TV's text box (letters, digits, symbols)
- Finds the TV automatically (mDNS). The IP address can also be entered by hand
- One-time pairing: two short codes shown on the TV

## Compatibility

Tested on a **Philips 2017 Android TV (model TPM171E, Android 8, MediaTek)**. Other Philips
Android TVs that expose **JointSpace API v6** (HTTPS port 1926) and the **Android TV Remote
service** (ports 6466/6467) should work. Requires Android 8.0+ on the phone/tablet.

The HDMI direct-switch buttons use the MediaTek TV input IDs
(`com.mediatek.tvinput/.hdmi.HDMIInputService/HW5…HW8`). On TVs with a different chipset,
use **Sources → All sources on TV…** instead, or adjust `MainActivity.hdmi()`.

## How it works

The app talks to two services that ship on Philips Android TVs:

| What | Protocol | Why |
|---|---|---|
| Power, Sources, Settings, Quick settings | Philips **JointSpace v6**: HTTPS `:1926`, digest auth, 4-digit PIN pairing | Stays reachable while the TV is in standby, so it can switch the TV **on** |
| Keys, text input, HDMI switching | **Android TV Remote v2**: TLS `:6466` commands, `:6467` pairing, protobuf, 6-character code pairing | Instant key presses, keyboard, deep links |

If the Android TV Remote service is unavailable, every button falls back to JointSpace
("Basic mode"). Only the keyboard and direct HDMI switching need the Android TV Remote connection.

The client certificate for the Android TV Remote protocol is generated on the phone in the
Android Keystore. The private key never leaves the device.

## Build

No Gradle, just the Android SDK command-line tools and a JDK (17 works):

```sh
# needs: $HOME/Android/build-tools/34.0.0 and $HOME/Android/platforms/android-34
./build.sh                       # -> TVRemote.apk (signed with a local keystore.jks, created on first build)
adb install -r TVRemote.apk
```

`build.sh` creates a local `keystore.jks` the first time. Keep it, because app updates must be
signed with the same key. It's git-ignored and must never be committed.

## Pairing

1. Turn the TV on and keep the phone on the same Wi-Fi.
2. Open the app and tap **Start**.
3. A **4-digit code** appears at the bottom of the TV for a few seconds. Enter it.
4. A **6-character code** appears in a box on the TV. Enter it.

Tap the status line at the top to re-pair or set the TV's IP address manually.

## Known TV quirks (seen on the 2017 model)

- The TV's **Android TV Remote service can crash after a standby/wake** and stay broken until
  the TV restarts. The app then runs in "Basic mode". Unplug the TV for ~10 s to recover.
- The TV drops keys sent in the first ~0.4 s after a new connection. The app waits for that.
- Wake-on-LAN magic packets don't wake this model. JointSpace's `Standby` key does.
- Some third-party launchers ignore the standard Settings/Sources key codes. That's why the app
  opens those screens through JointSpace instead.

## Credits

Protocol details were learned from these open-source projects and write-ups. Thanks to them:

- [tronikos/androidtvremote2](https://github.com/tronikos/androidtvremote2): Android TV Remote v2 (Python)
- [Aymkdn's Android TV Remote v2 notes](https://github.com/Aymkdn/assistant-freebox-cloud/wiki/Google-TV-(aka-Android-TV)-Remote-Control-(v2))
- [eslavnov/pylips](https://github.com/eslavnov/pylips): Philips JointSpace API (Python)

## Disclaimer

Not affiliated with, endorsed by, or supported by Philips, TP Vision or Google. "Philips" and
"Android TV" are trademarks of their respective owners. Use at your own risk.

## License

[Apache License 2.0](LICENSE)
