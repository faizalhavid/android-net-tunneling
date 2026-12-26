package com.nettunnel.engine

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.nettunnel.engine.databinding.ActivityMainBinding
import com.nettunnel.engine.network.NetworkMode
import com.nettunnel.engine.network.ShareConfigHelper
import com.nettunnel.engine.network.WifiDirectController
import com.nettunnel.engine.proxy.BandwidthPacer
import com.nettunnel.engine.settings.AppPreferences
import com.nettunnel.engine.stats.ThermalMonitor
import com.nettunnel.engine.stats.TunnelStats
import com.nettunnel.engine.stats.UsageReportFormatter
import com.nettunnel.engine.stats.UsageReportStore
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val uiHandler = Handler(Looper.getMainLooper())

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Proceed starting the service even if notification permission was denied;
        // Android still runs the foreground service, just without visible banner on some ROMs.
        startTunnelService()
    }

    private val wifiDirectPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results.values.any { it }
        if (granted) {
            WifiDirectController.startGroup(applicationContext)
        } else {
            binding.tvWifiDirectStatus.text = "Status: Permission denied"
        }
    }

    private val statsTicker = object : Runnable {
        override fun run() {
            renderStats()
            uiHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        restorePreferences()

        binding.btnToggle.setOnClickListener {
            if (TunnelStats.isStarting) return@setOnClickListener
            if (TunnelStats.isRunning) {
                stopTunnelService()
            } else {
                ensureNotificationPermissionAndStart()
            }
        }

        binding.btnUsageReport.setOnClickListener {
            showUsageReportsDialog()
        }

        binding.btnWifiDirect.setOnClickListener {
            if (WifiDirectController.state.active) {
                WifiDirectController.stopGroup()
            } else {
                ensureWifiDirectPermissionAndStart()
            }
        }

        binding.swThermalGuard.setOnCheckedChangeListener { _, isChecked ->
            AppPreferences.setThermalGuardEnabled(this, isChecked)
            if (!isChecked) {
                BandwidthPacer.thermalLimitMbps = 0.0
            }
        }

        binding.btnCopyWfdPass.setOnClickListener {
            val pass = WifiDirectController.state.passphrase
            if (pass.isNotBlank() && pass != "-") {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("WiFi Direct Password", pass))
                Toast.makeText(this, "Password copied", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Start WiFi Direct first", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnShowWfdQr.setOnClickListener {
            showWifiDirectQrDialog()
        }
    }

    override fun onResume() {
        super.onResume()
        uiHandler.post(statsTicker)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(statsTicker)
        super.onPause()
    }

    private fun ensureNotificationPermissionAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        startTunnelService()
    }

    private fun selectedNetworkMode(): NetworkMode = when (binding.rgNetworkMode.checkedRadioButtonId) {
        R.id.rbCellularOnly -> NetworkMode.CELLULAR_ONLY
        R.id.rbDefaultActive -> NetworkMode.DEFAULT_ACTIVE
        else -> NetworkMode.AUTO
    }

    private fun restorePreferences() {
        binding.etPort.setText(AppPreferences.getPort(this).toString())
        binding.etSpeedCap.setText(AppPreferences.getSpeedCapMbps(this).toString())
        binding.swThermalGuard.isChecked = AppPreferences.isThermalGuardEnabled(this)
        val checkedId = when (AppPreferences.getNetworkMode(this)) {
            NetworkMode.CELLULAR_ONLY -> R.id.rbCellularOnly
            NetworkMode.DEFAULT_ACTIVE -> R.id.rbDefaultActive
            NetworkMode.AUTO -> R.id.rbAuto
        }
        binding.rgNetworkMode.check(checkedId)
    }

    private fun startTunnelService() {
        val port = binding.etPort.text?.toString()?.trim()?.toIntOrNull()
            ?.takeIf { it in 1024..65535 }
            ?: TunnelForegroundService.DEFAULT_PORT
        val speedCap = binding.etSpeedCap.text?.toString()?.trim()?.toIntOrNull()
            ?.coerceAtLeast(0)
            ?: 0
        val mode = selectedNetworkMode()

        AppPreferences.setPort(this, port)
        AppPreferences.setSpeedCapMbps(this, speedCap)
        AppPreferences.setNetworkMode(this, mode)
        BandwidthPacer.manualLimitMbps = speedCap.toDouble()

        val intent = Intent(this, TunnelForegroundService::class.java).apply {
            action = TunnelForegroundService.ACTION_START
            putExtra(TunnelForegroundService.EXTRA_PORT, port)
            putExtra(TunnelForegroundService.EXTRA_NETWORK_MODE, mode.name)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun showWifiDirectQrDialog() {
        val wfd = WifiDirectController.state
        val port = TunnelStats.listenPort
        val socksUri = ShareConfigHelper.buildSocksUri(wfd.ownerIp, port)
        val wifiActive = wfd.active && wfd.ssid != "-" && wfd.passphrase != "-"

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 16)
        }

        if (wifiActive) {
            val wifiPayload = ShareConfigHelper.buildWifiQrPayload(wfd.ssid, wfd.passphrase)
            container.addView(TextView(this).apply {
                text = "1. Scan to join WiFi Direct (${wfd.ssid})"
            })
            container.addView(ImageView(this).apply {
                setImageBitmap(ShareConfigHelper.generateQrBitmap(wifiPayload, 420))
                setPadding(0, 12, 0, 24)
            })
        }

        container.addView(TextView(this).apply {
            text = "2. Scan/import SOCKS5 URI (iOS/Android: sing-box, V2Box, Shadowrocket, Potatso):\n$socksUri"
        })
        container.addView(ImageView(this).apply {
            setImageBitmap(ShareConfigHelper.generateQrBitmap(socksUri, 420))
            setPadding(0, 12, 0, 8)
        })

        AlertDialog.Builder(this)
            .setTitle("Cross-Platform Client QR")
            .setView(container)
            .setPositiveButton("Close", null)
            .setNeutralButton("Copy socks://") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("SOCKS5 URI", socksUri))
                Toast.makeText(this, "Copied: $socksUri", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun showUsageReportsDialog() {
        val reports = UsageReportStore.loadAll(this)
        val text = UsageReportFormatter.formatReportText(reports)
        AlertDialog.Builder(this)
            .setTitle("Usage Reports (Non-Realtime)")
            .setMessage(text)
            .setPositiveButton("Close", null)
            .setNeutralButton("Export JSON") { _, _ ->
                val json = UsageReportStore.exportJsonString(this)
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "application/json"
                    putExtra(Intent.EXTRA_SUBJECT, "NetTunnel Usage Reports")
                    putExtra(Intent.EXTRA_TEXT, json)
                }
                startActivity(Intent.createChooser(share, "Export Usage Reports"))
            }
            .setNegativeButton("Clear") { _, _ ->
                UsageReportStore.clear(this)
                Toast.makeText(this, "Usage reports cleared", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun stopTunnelService() {
        val intent = Intent(this, TunnelForegroundService::class.java).apply {
            action = TunnelForegroundService.ACTION_STOP
        }
        startService(intent)
    }

    private fun ensureWifiDirectPermissionAndStart() {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val allGranted = perms.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        if (allGranted) {
            WifiDirectController.startGroup(applicationContext)
        } else {
            wifiDirectPermissionLauncher.launch(perms)
        }
    }

    private fun renderStats() {
        val snap = TunnelStats.snapshot()
        val isBusy = TunnelStats.isStarting
        binding.tvStatus.text = when {
            snap.running -> getString(R.string.status_running) + " (:${snap.port})"
            isBusy -> getString(R.string.status_starting)
            TunnelStats.lastError != null -> "Error"
            else -> getString(R.string.status_stopped)
        }
        binding.tvNetwork.text = "Network: ${snap.networkLabel}"
        binding.tvSessions.text = "TCP: ${snap.activeTcp}  |  UDP: ${snap.activeUdp}"
        binding.tvSpeed.text = String.format(
            Locale.US,
            "TX: %.2f Mbps  |  RX: %.2f Mbps",
            snap.txMbps,
            snap.rxMbps
        )
        binding.tvTotal.text = "Total TX: ${UsageReportFormatter.formatBytes(snap.totalTxBytes)}  |  RX: ${UsageReportFormatter.formatBytes(snap.totalRxBytes)}"

        val tempC = ThermalMonitor.readBatteryTempC(this)
        if (snap.running) {
            TunnelStats.updateBatteryTemp(tempC)
            if (AppPreferences.isThermalGuardEnabled(this)) {
                if (tempC >= ThermalMonitor.HOT_CAP_TRIGGER_C) {
                    BandwidthPacer.thermalLimitMbps = ThermalMonitor.THERMAL_PACE_MBPS
                } else if (tempC <= ThermalMonitor.HOT_CAP_RELEASE_C) {
                    BandwidthPacer.thermalLimitMbps = 0.0
                }
            } else {
                BandwidthPacer.thermalLimitMbps = 0.0
            }
        }
        val activeCap = BandwidthPacer.effectiveLimitMbps()
        val tempTag = when {
            BandwidthPacer.thermalLimitMbps > 0.0 -> " [Thermal Pace ${ThermalMonitor.THERMAL_PACE_MBPS.toInt()} Mbps]"
            ThermalMonitor.isWarm(tempC) -> " (Warm)"
            else -> ""
        }
        val capTag = if (activeCap > 0.0 && BandwidthPacer.thermalLimitMbps <= 0.0) {
            String.format(Locale.US, " | Cap: %.0f Mbps", activeCap)
        } else {
            ""
        }
        binding.tvThermal.text = String.format(Locale.US, "Battery Temp: %.1f°C%s%s", tempC, tempTag, capTag)

        binding.btnToggle.text = when {
            snap.running -> getString(R.string.action_stop)
            isBusy -> getString(R.string.status_starting)
            else -> getString(R.string.action_start)
        }
        binding.btnToggle.isEnabled = !isBusy
        binding.etPort.isEnabled = !snap.running && !isBusy
        binding.etSpeedCap.isEnabled = !snap.running && !isBusy
        for (i in 0 until binding.rgNetworkMode.childCount) {
            binding.rgNetworkMode.getChildAt(i).isEnabled = !snap.running && !isBusy
        }

        val wfd = WifiDirectController.state
        binding.tvWifiDirectStatus.text = "Status: ${wfd.status}"
        binding.tvWifiDirectSsid.text = "SSID: ${wfd.ssid}"
        binding.tvWifiDirectPass.text = "Password: ${wfd.passphrase}"
        binding.tvWifiDirectIp.text = "IP: ${wfd.ownerIp}:${snap.port}  |  Clients: ${wfd.clientCount}"
        binding.tvWifiDirectCmd.text = "PC: sudo ./client-linux/start-direct.sh ${wfd.ownerIp}"
        binding.btnWifiDirect.text = if (wfd.active) "Stop WiFi Direct" else "Start WiFi Direct"
        binding.btnCopyWfdPass.isEnabled = wfd.active && wfd.passphrase != "-"
        binding.btnShowWfdQr.isEnabled = snap.running || wfd.active
    }
}
