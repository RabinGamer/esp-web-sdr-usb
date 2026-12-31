# ESP-WebSDR USB

Android app that wraps the [esp-web-sdr](https://github.com/ESPARGOS/esp-web-sdr) frontend in a
full-screen WebView and connects it to an ESP32 running [esp-sdr](https://github.com/ESPARGOS/esp-sdr)
firmware through a USB-UART adapter.

The original web frontend talks to the board through Web Serial / WebUSB. Those APIs are not
available in an Android WebView, so the app ships a small local WebSocket bridge instead:

```
WebView (bundled esp-web-sdr + patched serial-transport.js)
        │  ws://127.0.0.1:8765   binary = raw UART bytes, text = JSON control
        ▼
SerialWebSocketServer (Java-WebSocket, loopback only)
        ▼
UsbSerialBridge (usb-serial-for-android)
        ▼
CP2102 / CH340 / FTDI USB-UART adapter ──► ESP32 (2,000,000 baud, 8N1)
```

## Features

- Bundled esp-web-sdr UI in `app/src/main/assets/` (no network access needed to load the app).
- USB-UART support through `com.github.mik3y:usb-serial-for-android` 3.10.0:
  - Silicon Labs CP210x (`0x10c4`)
  - WCH CH340/CH341 (`0x1a86`)
  - FTDI FT232/FT2232/FT4232/FT232H/FT231X (`0x0403`)
- 8N1, no flow control, any baud rate accepted by the adapter (the UI tries 2,000,000 then
  1,000,000 baud). DTR/RTS/BREAK control lines are forwarded so the app can reset the ESP32 into
  normal firmware mode just like the browser version.
- Android USB host permission handling (system dialog, 60 s timeout, automatic grant after the user
  allows it) and a USB attach intent filter for the supported adapters.
- Immersive full-screen layout, WebView state preserved across configuration changes.
- The USB session is closed when the app goes to the background and re-opened when it returns.

## Requirements

- To build: JDK 17, Android SDK Platform 35, Build-Tools 35.0.0 (all handled by CI as well).
- To run: Android 7.0 (API 24) or newer with USB OTG support and an ESP32 connected through one of
  the supported USB-UART adapters.

## Build

```bash
./gradlew assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

The GitHub Actions workflow in `.github/workflows/build.yml` builds the same debug APK on every push
and uploads it as the `app-debug.apk` artifact. Pushing a version tag such as `v1.0.0` also publishes
a GitHub Release with the APK attached:

```bash
git tag -a v1.0.0 -m "ESP-WebSDR USB 1.0.0"
git push origin v1.0.0
```

## Usage

1. Connect the ESP32 (through the USB-UART adapter) to the phone with a USB OTG cable.
2. Launch **ESP-WebSDR USB**.
3. Tap **Connect ESP-SDR** and allow the app access to the USB device when Android asks.
4. Once a connection has succeeded, the USB identity is remembered and later launches (and returns
   from the background) reconnect automatically.

## WebSocket bridge protocol (`ws://127.0.0.1:8765`)

Only one client is served at a time; a new connection replaces the previous one.

| Direction | Frame | Meaning |
| --- | --- | --- |
| WebView → native | binary | Raw bytes to write to the UART. |
| native → WebView | binary | Raw bytes read from the UART. |
| WebView → native | text | `{"type":"open","baudRate":2000000,"dataBits":8,"stopBits":1,"parity":"none","flowControl":"none"}` |
| native → WebView | text | `{"type":"open","ok":true,"info":{"usbVendorId":4292,"usbProductId":60000}}` |
| native → WebView | text | `{"type":"open","ok":false,"error":"…"}` |
| WebView → native | text | `{"type":"setSignals","id":1,"dataTerminalReady":false,"requestToSend":true}` (`break` optional) |
| native → WebView | text | `{"type":"setSignals","id":1,"ok":true}` or `{"type":"setSignals","id":1,"ok":false,"error":"…"}` |
| WebView → native | text | `{"type":"close"}` (optional; closing the WebSocket also closes the port) |
| native → WebView | text | `{"type":"error","message":"…"}` followed by a WebSocket close (1011) on USB failure |

`serial-transport.js` implements the Web Serial port contract (`open`, `close`, `setSignals`,
`getInfo`, readable/writable streams, `kind: "websocket"`) on top of this protocol, so `radio.js`
is unchanged from upstream.

## Project layout

- `app/src/main/java/com/espargos/espwebsdr/MainActivity.kt` – full-screen WebView host, asset
  loader (`https://appassets.androidplatform.net/assets/index.html`), external link handling,
  lifecycle.
- `app/src/main/java/com/espargos/espwebsdr/SerialWebSocketServer.kt` – loopback WebSocket server and
  JSON/binary protocol.
- `app/src/main/java/com/espargos/espwebsdr/UsbSerialBridge.kt` – USB permission flow, serial port
  configuration, reader/writer threads, DTR/RTS/BREAK control.
- `app/src/main/assets/` – esp-web-sdr viewer assets with the patched `serial-transport.js` and a
  trimmed connect menu (firmware flashing and alternative-port options were removed).
