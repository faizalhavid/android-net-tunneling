package com.nettunnel.engine.proxy

import android.content.Context
import android.util.Log
import com.nettunnel.engine.network.WifiDirectController
import com.nettunnel.engine.stats.ThermalMonitor
import com.nettunnel.engine.stats.TunnelStats
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

/**
 * Lightweight local HTTP setup portal (default port 8080) so any client OS
 * (iOS / Android / Windows / Linux) can open http://192.168.49.1:8080 in a browser
 * to copy commands, download proxy.pac, or grab sing-box / NekoBox JSON config.
 */
class LocalSetupWebServer(
    private val context: Context,
    private val webPort: Int = DEFAULT_PORT
) {
    private var serverSocket: ServerSocket? = null
    private var executor = Executors.newCachedThreadPool { r ->
        Thread(r, "NetTunnel-WebSetup").apply { isDaemon = true }
    }

    @Volatile
    private var running = false

    fun start() {
        if (running) return
        val srv = ServerSocket()
        try {
            srv.reuseAddress = true
            srv.bind(InetSocketAddress("0.0.0.0", webPort), 16)
        } catch (e: IOException) {
            runCatching { srv.close() }
            Log.w(TAG, "Setup web server failed to bind :$webPort: ${e.message}")
            return
        }
        serverSocket = srv
        running = true
        if (executor.isShutdown) {
            executor = Executors.newCachedThreadPool { r ->
                Thread(r, "NetTunnel-WebSetup").apply { isDaemon = true }
            }
        }
        executor.execute {
            Log.i(TAG, "Local setup web server listening on 0.0.0.0:$webPort")
            while (running && !srv.isClosed) {
                val client = try {
                    srv.accept()
                } catch (_: IOException) {
                    if (!running || srv.isClosed) break
                    continue
                }
                executor.execute { handleRequest(client) }
            }
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { executor.shutdownNow() }
    }

    private fun handleRequest(socket: Socket) {
        try {
            socket.soTimeout = 5_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII))
            val requestLine = reader.readLine() ?: return
            val path = requestLine.split(" ").getOrNull(1)?.substringBefore('?') ?: "/"

            // Drain headers
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }

            val hostHeader = socket.localAddress?.hostAddress
                ?.takeIf { it != "0.0.0.0" && it != "::" && !it.startsWith("127.") }
                ?: WifiDirectController.state.ownerIp
            val proxyPort = TunnelStats.listenPort

            when (path) {
                "/proxy.pac" -> sendResponse(
                    socket,
                    "200 OK",
                    "application/x-ns-proxy-autoconfig; charset=utf-8",
                    buildPac(hostHeader, proxyPort),
                    "proxy.pac"
                )

                "/sing-box.json" -> sendResponse(
                    socket,
                    "200 OK",
                    "application/json; charset=utf-8",
                    buildSingBoxJson(hostHeader, proxyPort),
                    "nettunnel-sing-box.json"
                )

                "/status.json" -> sendResponse(
                    socket,
                    "200 OK",
                    "application/json; charset=utf-8",
                    buildStatusJson(hostHeader, proxyPort)
                )

                "/app.apk" -> sendFileResponse(
                    socket,
                    File(context.applicationInfo.sourceDir),
                    "application/vnd.android.package-archive",
                    "nettunnel-server.apk"
                )

                "/client.apk" -> {
                    val clientApk = findClientApk()
                    if (clientApk != null) {
                        sendFileResponse(
                            socket,
                            clientApk,
                            "application/vnd.android.package-archive",
                            "nettunnel-client.apk"
                        )
                    } else {
                        sendResponse(
                            socket,
                            "404 Not Found",
                            "text/plain; charset=utf-8",
                            "client.apk not found. Copy it to ${context.getExternalFilesDir(null)?.absolutePath}/client.apk"
                        )
                    }
                }

                else -> sendResponse(
                    socket,
                    "200 OK",
                    "text/html; charset=utf-8",
                    buildHtmlPage(hostHeader, proxyPort)
                )
            }
        } catch (_: IOException) {
            // Client closed early
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun sendResponse(
        socket: Socket,
        status: String,
        contentType: String,
        body: String,
        attachmentName: String? = null
    ) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val dispHeader = if (attachmentName != null) {
            "Content-Disposition: attachment; filename=\"$attachmentName\"\r\n"
        } else {
            ""
        }
        val headers = "HTTP/1.1 $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            dispHeader +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        val out = socket.getOutputStream()
        out.write(headers.toByteArray(StandardCharsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun sendFileResponse(
        socket: Socket,
        file: File,
        contentType: String,
        attachmentName: String
    ) {
        if (!file.exists() || !file.canRead()) {
            sendResponse(socket, "404 Not Found", "text/plain; charset=utf-8", "File not available")
            return
        }
        val headers = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${file.length()}\r\n" +
            "Content-Disposition: attachment; filename=\"$attachmentName\"\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        val out = socket.getOutputStream()
        out.write(headers.toByteArray(StandardCharsets.US_ASCII))
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val read = fis.read(buf)
                if (read <= 0) break
                out.write(buf, 0, read)
            }
        }
        out.flush()
    }

    private fun findClientApk(): File? {
        val ext = context.getExternalFilesDir(null)?.let { File(it, "client.apk") }
        if (ext != null && ext.exists()) return ext
        val internal = File(context.filesDir, "client.apk")
        return if (internal.exists()) internal else null
    }

    private fun buildPac(host: String, port: Int): String = """
        function FindProxyForURL(url, host) {
            if (isPlainHostName(host) ||
                shExpMatch(host, "*.local") ||
                isInNet(host, "10.0.0.0", "255.0.0.0") ||
                isInNet(host, "172.16.0.0", "255.240.0.0") ||
                isInNet(host, "192.168.0.0", "255.255.0.0") ||
                isInNet(host, "127.0.0.0", "255.0.0.0")) {
                return "DIRECT";
            }
            return "SOCKS5 $host:$port; DIRECT";
        }
    """.trimIndent()

    private fun buildSingBoxJson(host: String, port: Int): String {
        val root = JSONObject()
        val outbounds = org.json.JSONArray()
            .put(
                JSONObject()
                    .put("type", "socks")
                    .put("tag", "nettunnel")
                    .put("server", host)
                    .put("server_port", port)
                    .put("version", "5")
            )
            .put(JSONObject().put("type", "direct").put("tag", "direct"))
        val route = JSONObject()
            .put(
                "rules",
                org.json.JSONArray().put(
                    JSONObject()
                        .put("ip_is_private", true)
                        .put("outbound", "direct")
                )
            )
            .put("final", "nettunnel")
        root.put("outbounds", outbounds)
        root.put("route", route)
        return root.toString(2)
    }

    private fun buildStatusJson(host: String, port: Int): String {
        val wfd = WifiDirectController.state
        val temp = ThermalMonitor.readBatteryTempC(context)
        return JSONObject()
            .put("running", TunnelStats.isRunning)
            .put("server", host)
            .put("port", port)
            .put("network", TunnelStats.activeNetworkLabel)
            .put("activeTcp", TunnelStats.activeTcp.get())
            .put("activeUdp", TunnelStats.activeUdp.get())
            .put("batteryTempC", temp.toDouble())
            .put("wifiDirectActive", wfd.active)
            .put("wifiDirectBand", wfd.bandLabel)
            .put("wifiDirectClients", wfd.clientCount)
            .toString(2)
    }

    private fun buildHtmlPage(host: String, port: Int): String {
        val temp = ThermalMonitor.readBatteryTempC(context)
        val wfd = WifiDirectController.state
        return """
            <!doctype html>
            <html lang="en">
            <head>
              <meta charset="utf-8" />
              <meta name="viewport" content="width=device-width,initial-scale=1" />
              <title>NetTunnel Setup</title>
              <style>
                body{font-family:system-ui,-apple-system,sans-serif;background:#0f172a;color:#e2e8f0;margin:0;padding:20px}
                .wrap{max-width:640px;margin:0 auto}
                .card{background:#1e293b;border:1px solid #334155;border-radius:12px;padding:16px;margin-bottom:14px}
                h1{margin:0 0 6px;font-size:22px}
                h2{margin:0 0 10px;font-size:16px;color:#93c5fd}
                code,pre{background:#0b1220;color:#e2e8f0;padding:8px 10px;border-radius:8px;display:block;overflow-x:auto;font-size:13px}
                a.btn,button.btn{display:inline-block;margin:6px 6px 0 0;padding:9px 14px;border-radius:8px;border:none;background:#2563eb;color:#fff;text-decoration:none;font-weight:600;cursor:pointer;font-size:13px}
                .muted{color:#94a3b8;font-size:13px}
              </style>
            </head>
            <body>
              <div class="wrap">
                <h1>NetTunnel Local Setup</h1>
                <p class="muted">SOCKS5 Server: <strong>$host:$port</strong> • ${TunnelStats.activeNetworkLabel} • Battery: ${String.format(java.util.Locale.US, "%.1f°C", temp)}</p>

                <div class="card">
                  <h2>Status</h2>
                  <p class="muted">TCP: ${TunnelStats.activeTcp.get()} | UDP: ${TunnelStats.activeUdp.get()} | WiFi Direct: ${if (wfd.active) "Active (${wfd.bandLabel}, ${wfd.clientCount} clients)" else "Off"}</p>
                  <a class="btn" href="/proxy.pac">Download proxy.pac</a>
                  <a class="btn" href="/sing-box.json">Download sing-box.json</a>
                  <a class="btn" href="/app.apk">Download Server APK</a>
                  ${if (findClientApk() != null) "<a class=\"btn\" href=\"/client.apk\">Download Client APK</a>" else ""}
                  <a class="btn" href="/status.json">status.json</a>
                </div>

                <div class="card">
                  <h2>Android / iOS (NekoBox, v2rayNG, Shadowrocket, Potatso)</h2>
                  <p class="muted">Type: <strong>SOCKS5</strong> • Host: <strong>$host</strong> • Port: <strong>$port</strong> • Auth: none (enable <strong>Bypass LAN</strong>)</p>
                  <pre id="uri">socks://$host:$port#NetTunnel</pre>
                  <button class="btn" onclick="navigator.clipboard.writeText('socks://$host:$port#NetTunnel')">Copy socks:// URI</button>
                </div>

                <div class="card">
                  <h2>Linux (Direct IP / WiFi Direct)</h2>
                  <pre>sudo ./client-linux/start-direct.sh $host --no-ipv6-leak</pre>
                </div>

                <div class="card">
                  <h2>Windows (PowerShell as Admin)</h2>
                  <pre>.\client-windows\start-direct.ps1 -PhoneIp $host</pre>
                </div>
              </div>
            </body>
            </html>
        """.trimIndent()
    }

    companion object {
        private const val TAG = "LocalSetupWebServer"
        const val DEFAULT_PORT = 8080
    }
}
