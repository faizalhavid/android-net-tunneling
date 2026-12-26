# Project Plan: Custom High-Speed Android Tethering & Tunneling Engine

Dokumen ini adalah versi pembaruan dari rencana arsitektur dengan **3 perbaikan kritis** agar sistem dapat berjalan stabil di Android 14+ dan mendukung trafik TCP/UDP penuh melalui kabel USB (`adb forward`).

## 1. Perbaikan Arsitektur Utama

### 1.1 UDP-in-TCP di Atas `adb forward` (`CMD 0x05`)
* **Masalah:** `adb forward tcp:1080 tcp:1080` hanya meneruskan stream **TCP**, bukan datagram UDP. Jika klien PC mencoba memakai `UDP ASSOCIATE` standar (RFC 1928) lewat `adb forward`, trafik game online, VoIP, QUIC, dan DNS UDP akan gagal.
* **Solusi:**
  * Sisi PC menggunakan `hev-socks5-tunnel` dengan konfigurasi `udp: 'tcp'`.
  * Sisi Android mengimplementasikan:
    1. **`CMD 0x01` (`CONNECT`)**: Relay TCP standar dengan `Direct ByteBuffer`, `TCP_NODELAY`, dan tuned `SO_RCVBUF`/`SO_SNDBUF`.
    2. **`CMD 0x05` (`FWD_UDP`)**: Ekstensi UDP-in-TCP kompatibel `hev-socks5-core` untuk membungkus datagram UDP di dalam satu stream TCP:
       ```text
       +--------+--------+------+----------+----------+----------+
       | DATLEN | HDRLEN | ATYP | DST.ADDR | DST.PORT |   DATA   |
       +--------+--------+------+----------+----------+----------+
       |   2    |   1    |  1   | Variable |    2     | Variable |
       +--------+--------+------+----------+----------+----------+
       ```
       - `DATLEN` (2 byte big-endian): panjang payload `DATA`.
       - `HDRLEN` (1 byte): panjang header mulai dari `DATLEN` sampai akhir `DST.PORT`.
       - `ATYP` (1 byte): `0x01` (IPv4), `0x03` (domain), `0x04` (IPv6).
    3. **`CMD 0x03` (`UDP ASSOCIATE`)**: Tetap didukung untuk mode non-ADB seperti WiFi Direct atau LAN lokal.

### 1.2 Android 14+ Foreground Service & Notification Permission
* Deklarasi wajib di `AndroidManifest.xml`:
  * `android.permission.FOREGROUND_SERVICE`
  * `android.permission.FOREGROUND_SERVICE_SPECIAL_USE` (dengan `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" ... />`)
  * `android.permission.POST_NOTIFICATIONS` (diminta saat runtime di Android 13+)
* Memanggil `ServiceCompat.startForeground(...)` dengan `ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE` agar tidak memicu `MissingForegroundServiceTypeException` di Android 14+.

### 1.3 `ConnectivityManager` Network Binding + Fallback
* Mendukung 3 mode pemilihan jaringan keluar di UI Android:
  * **`AUTO` (Default):** Meminta `TRANSPORT_CELLULAR` terlebih dahulu; jika tidak tersedia/gagal (misalnya saat WiFi Sharing aktif, kartu SIM tidak ada, atau di emulator), otomatis fallback ke `activeNetwork` / default socket factory.
  * **`CELLULAR_ONLY`:** Memaksa binding ke `TRANSPORT_CELLULAR` (mencegah trafik bocor lewat WiFi).
  * **`DEFAULT_ACTIVE`:** Menggunakan `activeNetwork` HP saat ini (cocok untuk mode WiFi Share seperti PdaNet+).

## 2. Struktur Direktori

```text
android-net-tunneling/
├── plan.md
├── README.md
├── android/
│   ├── settings.gradle.kts
│   ├── build.gradle.kts
│   └── app/
│       ├── build.gradle.kts
│       └── src/main/
│           ├── AndroidManifest.xml
│           └── java/com/nettunnel/engine/
│               ├── MainActivity.kt
│               ├── TunnelForegroundService.kt
│               ├── network/NetworkBinder.kt
│               ├── proxy/
│               │   ├── Socks5Protocol.kt
│               │   ├── Socks5Server.kt
│               │   ├── TcpRelayHandler.kt
│               │   ├── UdpInTcpHandler.kt
│               │   └── UdpAssociateHandler.kt
│               └── stats/TunnelStats.kt
└── client-linux/
    ├── config/hev-socks5-tunnel.yml
    ├── start-tunnel.sh
    └── stop-tunnel.sh
```

## 3. Optimasi Performa & Keandalan
* **Buffer Pool / Direct ByteBuffer:** Mengurangi alokasi objek dan GC pause saat trafik tinggi.
* **TCP Tuning:** `TCP_NODELAY = true`, `SO_RCVBUF = 256 KB`, `SO_SNDBUF = 256 KB`, `SO_KEEPALIVE = true`.
* **UDP Session Timeout:** Sesi UDP yang idle selama 60 detik ditutup otomatis untuk mencegah kebocoran file descriptor dan memori.
* **Policy Routing & Cleanup Trap di Linux:** Menggunakan tabel routing terpisah (`table 100`) dan `ip rule` + `trap EXIT INT TERM` sehingga saat skrip berhenti, tabel routing kembali bersih tanpa merusak koneksi host atau QEMU/Docker.
