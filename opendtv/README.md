# OpenDTV Server for Android

OpenDTV Server uses OpenDTV's IT9175 tuner driver and MPEG-TS parser to serve ISDB-T channels from an Android TV box. The APK does not include the local video player, Media3/ExoPlayer, or FFmpeg software decoders. It exposes a small LAN web dashboard, M3U playlist, and HTTP MPEG-TS stream.

## Hardware and Android

- Android TV / Android box with USB host support and a working USB OTG host stack (Android 9+ recommended; API 21 is the app minimum).
- GMA Now or compatible IT9175 dongle (`048d:275a`).
- Antenna and ISDB-T signal coverage.

USB host access is a user-granted Android permission. Open the app once and choose **Connect tuner / grant USB access** after connecting the dongle. The Android system may require a new grant after a reboot or reconnect.

## Build

Install Android Studio and Android SDK Platform 35, then open this `opendtv/` directory as the project. Select JDK 17 as the Gradle JDK in **Settings > Build, Execution, Deployment > Build Tools > Gradle**, sync the project, then use **Build > Build Bundle(s) / APK(s) > Build APK(s)**.

The Android Gradle Plugin 8.6.1 is paired with Gradle 8.7 and JDK 17. Android Studio creates `local.properties` for the SDK on your machine; that file is intentionally not versioned. No media-player libraries or external Java dependencies are needed.

For command-line builds, install JDK 17 and Android SDK Platform 35, set `ANDROID_HOME` (or `ANDROID_SDK_ROOT`) to your SDK directory, then run:

```sh
./gradlew :app:assembleDebug
```

On Windows, use `gradlew.bat :app:assembleDebug`. The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

Install the APK, start **OpenDTV Server**, and grant tuner access. The app starts a foreground service and displays the server address. The service also starts at boot by default; disable **Start server automatically after boot** in the app if undesired. Some Android TV firmwares require their own autostart/auto-launch setting.

## Dashboard and endpoints

The dashboard is served at `http://<box-ip>:8787/`.

| Endpoint | Behavior |
|---|---|
| `GET /api/status` | Server, tuner, signal, and scan status as JSON |
| `GET /api/channels` | Last scanned channels as JSON |
| `POST /api/scan?mode=quick` | Scan known Philippine UHF multiplex frequencies |
| `POST /api/scan?mode=full` | Scan UHF 14–50 (473.143–695.143 MHz) |
| `GET /api/playlist.m3u` | M3U playlist for IPTV clients |
| `GET /stream?frequencyKhz=<kHz>&serviceId=<id>` | Selected service as an MPEG-TS byte stream |

Scanning uses the USB tuner exclusively until complete. The dongle is a single tuner: one multiplex and one selected service are streamed at a time. Simultaneous clients can share the current stream; switching channel or scanning disconnects them. A full scan can take several minutes.

The server listens on all network interfaces and has no authentication or TLS so standard IPTV clients can use the playlist directly. Keep port 8787 on a trusted LAN and do not forward it to the public internet.

## Project layout

```text
ph.opendtv.source  IT9175 USB tuner and transport stream source
ph.opendtv.ts      MPEG-TS demux, service metadata, single-service filter, and byte pipe
ph.opendtv.tv      Shared tuner owner and USB permission flow
ph.opendtv.server  Boot receiver, foreground service, HTTP server, and M3U/TS streaming
ph.opendtv         Android setup screen and USB diagnostic screen
```

The Android build excludes the previous player screens, TV-input playback implementation, BML viewer, caption views, and player source set. The associated upstream sources remain available in the fork history, but are not compiled into this server APK.

## Tuner status

The IT9175 driver implements USB endpoint discovery, firmware initialization, tuning, lock detection, and signal reporting. Hardware support should be verified on the target dongle/box. Use the app's USB probe screen when diagnosing device enumeration and permissions. No descrambling or B-CAS support is included.

The tuner implementation is based on observable device behavior and does not bundle vendor driver libraries. OpenDTV code is MIT licensed; see [`../LICENSE`](../LICENSE).
