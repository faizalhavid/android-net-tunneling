# Android Net Tunneling Engine

High-speed user-space Android tethering & tunneling engine menggunakan **SOCKS5 (TCP + UDP-in-TCP `CMD 0x05` + native `UDP ASSOCIATE` `CMD 0x03`)** di sisi Android dan **`hev-socks5-tunnel`** di sisi Linux melalui **USB (`adb forward`)** atau **WiFi Direct 5 GHz (tanpa kabel USB)**.

Lihat detail arsitektur dan protokol di [plan.md](plan.md).

## Screenshot Aplikasi

<p align="center">
  <img src="docs/app-screenshot.png" alt="NetTunnel Engine running with Cellular (rmnet) and WiFi Direct 5 GHz" width="320" />
</p>

*(SSID, password WiFi Direct, dan ikon notifikasi pada screenshot telah disensor untuk privasi.)*

## Fitur Utama
- **Unifikasi Trafik (No Root):** Semua koneksi keluar dibuat oleh aplikasi Android (`ConnectivityManager.bindSocket`) sehingga tidak memakai interface hotspot/APN DUN bawaan OS.
- **Full TCP + UDP Tunneling (`tun0`):**
  - **Mode USB (`adb forward`):** Memakai ekstensi **UDP-in-TCP (`CMD 0x05`)** yang kompatibel dengan `hev-socks5-tunnel` (`udp: 'tcp'`).
  - **Mode WiFi Direct 5 GHz (No USB):** Memakai **native `UDP ASSOCIATE` (`CMD 0x03`)** tanpa overhead `adbd` maupun TCP-over-TCP (fallback otomatis ke 2.4 GHz jika perangkat tidak mendukung 5 GHz P2P).
- **High-Concurrency Pool & Socket Tuning:** Dedicated `ThreadPoolExecutor` (16–512 thread, bebas bottleneck 64-thread `Dispatchers.IO`), `TCP_NODELAY`, `SO_RCVBUF`/`SO_SNDBUF = 512 KB`, dan `MTU = 1400`.
- **Android 14+ Compliant:** `ForegroundService` bertipe `specialUse`, izin `POST_NOTIFICATIONS`, serta `NEARBY_WIFI_DEVICES` (`neverForLocation`) dengan fallback `ACCESS_FINE_LOCATION` untuk Android ≤ 12.
- **Network Mode dengan Fallback:** `Auto (Cellular → Default)`, `Cellular Only`, atau `Default Active` (mode WiFi Share/emulator).
- **Hotspot Sharing 0 Konfigurasi (`--share`):** Opsi NAT + `iptables -I FORWARD 1` + TCP MSS clamping di PC Linux agar perangkat lain yang konek ke hotspot PC langsung mendapat internet penuh dengan cleanup otomatis saat `Ctrl+C`.

## Komponen
- **`android/`**: Aplikasi Android (Kotlin + Material 3 DayNight + `WifiP2pManager` + server SOCKS5 port `1080`).
- **`client-linux/`**:
  - `config/hev-socks5-tunnel.yml` (mode USB `udp: 'tcp'`, `mtu: 1400`).
  - `config/hev-socks5-tunnel-direct.yml` (template mode WiFi Direct / LAN `udp: 'udp'`).
  - `start-tunnel.sh` (automasi `adb forward` + policy routing `table 100` + `--share` + cleanup trap).
  - `start-direct.sh` (automasi WiFi Direct / IP langsung + `--share` + cleanup trap).
  - `stop-tunnel.sh` (cleanup manual darurat).

## Quickstart

### 1. Build & Install Aplikasi Android (tanpa Android Studio)
```bash
cd android
./gradlew assembleDebug --offline --no-daemon
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.nettunnel.engine/.MainActivity
```

### 2. Mode A — USB Tunnel (`adb forward`)
```bash
# Uji cepat SOCKS5 TCP (tanpa root)
adb forward tcp:1080 tcp:1080
curl -4 -x socks5h://127.0.0.1:1080 https://ifconfig.me

# Full-system TUN tunnel (TCP + UDP-in-TCP)
sudo ./client-linux/start-tunnel.sh

# Dengan sharing NAT ke perangkat lain lewat Hotspot PC
sudo ./client-linux/start-tunnel.sh --share
```

### 3. Mode B — WiFi Direct 5 GHz (No USB, Native UDP)
1. Di HP: nyalakan **Data Seluler**, **WiFi**, dan **Lokasi/GPS** (Android ≤ 12).
2. Di aplikasi **NetTunnel**: tekan **Start Server** → **Start WiFi Direct**.
3. Sambungkan client ke **SSID** & **Password** yang tampil di layar HP (atau tekan **`Show QR (WiFi + SOCKS5 URI)`**).
4. Jalankan tunnel sesuai OS client:
   - **Linux:**
     ```bash
     sudo ./client-linux/start-direct.sh 192.168.49.1 --no-ipv6-leak
     ```
   - **Windows (PowerShell as Admin + `wintun.dll`):** lihat [client-windows/README.md](client-windows/README.md)
     ```powershell
     .\client-windows\start-direct.ps1 -PhoneIp 192.168.49.1
     ```
   - **Android / iOS (tanpa root):** konek WiFi Direct, lalu scan/import URI **`socks://192.168.49.1:1080#NetTunnel`** ke **sing-box**, **V2Box**, **Shadowrocket**, atau **Potatso**.

### 4. Verifikasi Koneksi
> **Catatan:** SOCKS5 tidak meneruskan ICMP (`ping`), jadi gunakan `curl` dan `dig` untuk tes koneksi.
```bash
curl -4 https://1.1.1.1/cdn-cgi/trace | head -n 5
dig @1.1.1.1 google.com +short
```
Tekan **`Ctrl+C`** pada skrip untuk menghentikan tunnel dan mengembalikan routing PC ke kondisi awal.
