# NetTunnel Windows Client (WiFi Direct / Direct IP)

Menghubungkan PC/Laptop Windows ke **NetTunnel Android Server** menggunakan **`hev-socks5-tunnel` + `wintun`** (TCP + native UDP untuk Steam, game online, dan browser).

## Persiapan (Sekali Saja)
1. Download release Windows terbaru `hev-socks5-tunnel` dari GitHub Releases (`heiher/hev-socks5-tunnel`).
2. Download `wintun.dll` (`amd64`) dari `https://www.wintun.net/` dan letakkan satu folder dengan `hev-socks5-tunnel.exe` (atau tambahkan ke `PATH`).

## Cara Pakai
1. Di HP Android: buka **NetTunnel** → **Start Server** → **Start WiFi Direct**.
2. Sambungkan WiFi Windows ke **SSID** & **Password** yang tampil di HP (atau scan QR).
3. Buka **PowerShell as Administrator**, lalu jalankan:
   ```powershell
   .\client-windows\start-direct.ps1 -PhoneIp 192.168.49.1
   ```
4. Uji koneksi:
   ```powershell
   curl.exe -4 https://1.1.1.1/cdn-cgi/trace
   ```
5. Tekan **`Ctrl+C`** untuk berhenti dan otomatis mengembalikan routing Windows.
