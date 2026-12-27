# Android Net Tunneling Engine

Turn an unrooted Android phone into a high-speed SOCKS5 tethering server that handles both **TCP and UDP** traffic without tripping standard OS hotspot routing. It runs directly over **USB (`adb forward`)** or **5 GHz WiFi Direct** and feeds a full virtual network interface (`tun0`) on your PC.

Architecture notes and protocol details live in [plan.md](plan.md).

<p align="center">
  <img src="docs/app-screenshot.png" alt="NetTunnel Engine running on Android over cellular with 5 GHz WiFi Direct active" width="320" />
</p>

*(WiFi Direct SSID, password, and notification icons are blurred for privacy.)*

## Why this exists

- **Built-in OS tethering** splits cellular and hotspot traffic onto separate interfaces, often changes packet TTL, and routes through a DUN APN — making it easy for carriers to throttle or cap hotspot usage separately.
- **Traditional HTTP proxies (like PdaNet+ HTTP mode)** only carry TCP, so online games, VoIP, QUIC/HTTP3, and apps like Steam break unless you work around them.

NetTunnel runs a local SOCKS5 server inside a regular Android app and binds outgoing sockets directly to your phone's cellular (or active) network via `ConnectivityManager`. On the computer side, `hev-socks5-tunnel` creates a virtual `tun0` adapter so every app uses the connection automatically.

## What's included

- **Android server app (`android/`)**
  - **SOCKS5 over USB (`CMD 0x05` UDP-in-TCP):** Custom framing compatible with `hev-socks5-tunnel` (`udp: 'tcp'`) so UDP works over TCP-only `adb forward`.
  - **5 GHz WiFi Direct (`CMD 0x03` native UDP Associate):** Skips `adbd` overhead and TCP-over-TCP blocking for higher peak speeds, falling back to 2.4 GHz if a device doesn't support 5 GHz P2P.
  - **Java NIO TCP relay:** Single-thread `Selector` loop using 64 KB direct `ByteBuffer`s to keep CPU usage and heat down during multi-gigabyte downloads.
  - **Local setup portal (`:8080`):** Open `http://192.168.49.1:8080` from any connected device to grab `proxy.pac`, `sing-box.json`, `status.json`, or download the server/client APK directly (`/app.apk`, `/client.apk`).
  - **Thermal guard & optional speed cap:** Token-bucket pacer (`0` = unlimited) and optional automatic cooling throttle (`6 Mbps` at `>= 43°C`, released at `<= 40°C`).
  - **Offline session reports:** Logs completed sessions (TX/RX, peak/avg Mbps, max concurrent TCP/UDP, failed connects, `onLost` network drops, and battery temperature) to JSON for later review and export.
  - **Quick Settings tiles & QR sharing:** Separate tiles for the server and WiFi Direct, plus QR codes for joining WiFi Direct and importing `socks://192.168.49.1:1080#NetTunnel`.
  - **Android 14+ compliant:** Uses `specialUse` foreground service type, runtime `POST_NOTIFICATIONS`, and `NEARBY_WIFI_DEVICES` (`neverForLocation`) with `ACCESS_FINE_LOCATION` fallback on Android 12 and below.
- **Linux client (`client-linux/`)**
  - `start-tunnel.sh` — USB bridge via `adb forward` with an auto-reconnect watchdog, policy routing (`table 100`), `--share` (NAT + TCP MSS clamping for zero-config hotspot sharing), and `--no-ipv6-leak`.
  - `start-direct.sh` — Direct IP / WiFi Direct launcher with native UDP (`CMD 0x03`), `--share`, and `--no-ipv6-leak`.
  - `stop-tunnel.sh` — Emergency cleanup script to drop `tun0`, rules, and forwards.
  - `analyze-report.py` — Pure Python analyzer for exported `usage_reports.json`.
- **Windows client (`client-windows/`)**
  - `start-direct.ps1` — PowerShell launcher for `hev-socks5-tunnel.exe` + `wintun.dll`. See [client-windows/README.md](client-windows/README.md).

## Releases & Prebuilt APKs

Download the latest ready-to-install APK directly from [GitHub Releases](https://github.com/faizalhavid/android-net-tunneling/releases) — no Android Studio required.

- **Latest release (`v1.0.1`):** Separates `capRejects` from `failedConnects` telemetry, improves cellular `onLost` recovery status, detects pre-throttled sessions in `Usage Reports`, and adds customizable thresholds (`--low-peak-mbps`, `--min-duration-sec`, `--fail-ratio`) to `client-linux/analyze-report.py`.
- **Previous (`v1.0.0`):** Initial stable release with USB (`CMD 0x05`), 5 GHz WiFi Direct (`CMD 0x03`), NIO `Selector` TCP relay + idle reaper, local setup portal (`:8080`), QR sharing, and Windows/Linux launchers.

## Quickstart

### 1. Build and install the Android app

You don't need Android Studio open — grab a prebuilt APK from the **GitHub Actions** artifacts tab, or build locally with the Gradle wrapper:

```bash
cd android
./gradlew assembleDebug --no-daemon
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.nettunnel.engine/.MainActivity
```

### 2. Option A — USB tunnel (Linux)

```bash
# Quick SOCKS5 check without root
adb forward tcp:1080 tcp:1080
curl -4 -x socks5h://127.0.0.1:1080 https://ifconfig.me

# Full-system TCP + UDP-in-TCP tunnel
sudo ./client-linux/start-tunnel.sh --no-ipv6-leak

# Also share via this PC's WiFi hotspot (0 config for other devices)
sudo ./client-linux/start-tunnel.sh --no-ipv6-leak --share
```

### 3. Option B — 5 GHz WiFi Direct (no USB, native UDP)

1. On the phone, turn on **Mobile Data**, **WiFi** (no router needed), and **Location** (required on Android 12 and below).
2. In **NetTunnel**, tap **Start Server**, then **Start WiFi Direct**.
3. Connect your client to the shown SSID and password (or scan the WiFi QR code).
4. Start the tunnel on your client:
   - **Linux:**
     ```bash
     sudo ./client-linux/start-direct.sh 192.168.49.1 --no-ipv6-leak
     ```
   - **Windows (PowerShell as Administrator):**
     ```powershell
     .\client-windows\start-direct.ps1 -PhoneIp 192.168.49.1
     ```
   - **Android / iOS:** Open `http://192.168.49.1:8080` on the phone browser to download `sing-box.json` / `proxy.pac`, or add a manual **SOCKS5** profile (`192.168.49.1`, port `1080`, no auth, **Bypass LAN** enabled) in NekoBox, v2rayNG, sing-box, Shadowrocket, or Potatso.

### 4. Verify the connection

SOCKS5 does not tunnel ICMP, so `ping` will time out even when the tunnel is healthy. Test with `curl` and `dig` instead:

```bash
curl -4 https://1.1.1.1/cdn-cgi/trace | head -n 5
dig @1.1.1.1 google.com +short
```

Press **`Ctrl+C`** to stop the script and restore your routing table automatically.

## Analyzing session reports

Export `usage_reports.json` from **Usage Reports → Export JSON** in the Android app, then run:

```bash
python3 client-linux/analyze-report.py usage_reports.json
```

It prints per-transport averages/peaks, concurrent session high-water marks, network drop counts, and battery temperature buckets so you can tell thermal resets apart from carrier shaping.

## Sharing the APK over WiFi Direct

While the server is running, other Android devices on the same WiFi Direct group can grab the APK straight from the browser:

- Server APK: `http://192.168.49.1:8080/app.apk`
- Optional client APK: push any `client.apk` to `/sdcard/Android/data/com.nettunnel.engine/files/client.apk` and it will appear at `http://192.168.49.1:8080/client.apk`.

## Notes

- No client-side software can bypass hard data caps or FUP enforced on the carrier's servers. NetTunnel only removes local bottlenecks and keeps traffic cleanly inside your Android app's sockets.
- Companion Android `VpnService` client code lives in a separate repository (`android-net-tunnel-client`).
