# Beatro Light — Wireless BLE Controller for BEATRO Concert Wristbands

An offline **Android app** (plus a bonus **Chrome Web Bluetooth** page) to manually control the colors and effects of **BEATRO / Beatlight** concert LED wristbands and lightsticks (tested on **`BLB-04-COJ-V1`** / `BLB-04 PWM` Nordic nRF52 hardware) wirelessly over Bluetooth Low Energy (BLE).

## Features

- **One-Tap BLE Scan & Auto-Reconnect** — Highlights BEATRO wristbands (`BLB-*`, `8ec91001`) and remembers your last paired bracelet for instant reconnection.
- **NFC Tap-to-Connect** — While the app is open, tap your bracelet's NFC coil to the back of your phone to read its embedded BLE MAC (`Record 1`) and connect automatically.
- **Live Color Wheel & Swatches** — Smooth touch HSV color wheel, brightness slider (`0%–100%`), 12 quick concert presets, White/OFF toggles, and saved favorite colors.
- **Music Beat Sync (`♫ Music Sync`)** — Syncs your bracelet in real time to songs playing on your phone (Spotify, YouTube Music, etc.):
  - **Phone Audio mode** taps Android's audio output mix (`Visualizer(0)`) so it works even with headphones!
  - **Microphone fallback** listens via a bass-filtered PCM beat detector for speakers & live music.
  - **3 reactive styles** (**Beat Colors**, **Color Pulse**, **Smooth Meter**), live beat meter, adjustable sensitivity, and background foreground-service keep-alive so it keeps pulsing while you switch music apps.
- **Hardware & Live Effects**:
  - On-bracelet modes: **Solid** (`0x01`), **Strobe** (`0x02`), **Breathe** (`0x03`), **Fade** (`0x04`), and **Native Rainbow** (`8ec91004` `0x71` with speed & brightness control).
  - App-driven modes: **Smooth Cycle**, **Party Hop**, and **Beat Tap** (tap in rhythm to pulse to music).
- **Protocol Lab** — Toggle header bytes (`00 00` / `0F 00`), test experimental opcodes (`0x14`–`0x21`), send custom hex packets to `8ec91002` / `8ec91004`, enable `BLEGOODBYE` on disconnect, and view live TX logs.
- **DFU Safety Guard** — Permanently blocks writes to Nordic Secure DFU UUIDs (`0xFE59` / `8ec90001`–`8ec90004`) to prevent accidental bootloader triggers.

## Download & Install (Android)

1. Download **`BeatroLight-v1.1.0.apk`** from the [Releases](../../releases) page.
2. Transfer/open it on your Android phone (Android 8.0 / API 26+) and install it.
3. Put your BEATRO bracelet into Bluetooth pairing mode (hold or double-click the button until it blinks blue), open **Beatro Light**, and tap **Scan** (or tap the bracelet's NFC coil to the back of your phone).

> **Note:** Make sure no other BLE app (like *nRF Connect*) is currently connected to the bracelet—BEATRO nRF52 firmware accepts one BLE connection at a time.

## BLE Protocol Summary (`BLB-04` / BEATRO nRF52)

| Characteristic | UUID | Purpose |
|---|---|---|
| Vendor Service | `8ec91001-f315-4f60-9fb8-838830daea50` | BEATRO primary BLE service |
| Light Control | `8ec91002-f315-4f60-9fb8-838830daea50` | 8-byte color/effect command (`CMD CO ART RR GG BB P1 P2`) |
| Seat Mapping | `8ec91003-f315-4f60-9fb8-838830daea50` | Concert seat mapping (not required for color control) |
| Event Channel | `8ec91004-f315-4f60-9fb8-838830daea50` | 20-byte events (`0x71` Native Rainbow, `0x0F ... BLEGOODBYE`) |
| Status | `8ec91005-f315-4f60-9fb8-838830daea50` | Device status notifications |
| Battery Level | `00002a19-0000-1000-8000-00805f9b34fb` | Standard GATT Battery Service (`0x180F`) |

### Example Light Packet (`8ec91002`)
```text
01 00 00 FF 00 00 01 2C   -> Solid Red
02 00 00 00 FF 00 01 2C   -> Strobe Green
03 00 00 00 00 FF 01 2C   -> Breathe Blue
```

## Build from Source

Requires Android SDK (`compileSdk 37`, `minSdk 26`, `targetSdk 36`) and JDK 17+.

```bash
./gradlew assembleDebug
```

The built APK will be output to `app/build/outputs/apk/debug/app-debug.apk`.

## Web Bluetooth Version

A standalone single-file Chrome Web Bluetooth controller is also included at [`web/index.html`](web/index.html) (serve over `localhost` or HTTPS and open in Chrome).

## License

MIT
