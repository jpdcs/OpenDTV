# OpenDTV Server

An Android headless ISDB-T tuner server based on [OpenDTV](https://github.com/jpdcs/OpenDTV), designed for the GMA Now / IT9175 USB dongle (`048d:275a`). The app streams one selected TV service as MPEG transport stream over HTTP and provides an M3U playlist and browser-based channel setup.

## Quick start

1. Build and install the APK from [`opendtv/`](opendtv/README.md) on an Android TV box with USB host support.
2. Connect the GMA Now dongle and antenna, open **OpenDTV Server**, and grant Android USB access.
3. Open the dashboard shown in the app, run a quick or full scan, and load the generated M3U playlist in an IPTV client.
4. Enable **Start server automatically after boot**. Android runs the server as a foreground service; use the app's **Stop server** button to stop it.

The dashboard is at `http://<android-box-ip>:8787/`. The playlist is `/api/playlist.m3u`; each channel URL returns an MPEG-TS stream. The current implementation supports one tuned multiplex/service at a time. Switching channels interrupts existing streams.

## Important limitations

- USB access is granted by Android and may need to be granted again after reconnecting the dongle or rebooting. Open the app and use **Connect tuner / grant USB access** if the server cannot access the tuner.
- Android TV vendor firmware may block boot receivers or foreground services until the app is opened once. Autostart behavior depends on the box's firmware.
- The HTTP server has no authentication or TLS. Keep it on a trusted home network; do not expose port 8787 to the internet.
- The tuner driver is written for the IT9175 family and has previously been hardware-tested on a PT275. Verify operation on the specific GMA Now dongle and Android box.

See [`opendtv/README.md`](opendtv/README.md) for build instructions, API endpoints, and technical details.
