package com.nettunnel.engine

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.nettunnel.engine.databinding.ActivityMainBinding
import com.nettunnel.engine.network.NetworkMode
import com.nettunnel.engine.network.WifiDirectController
import com.nettunnel.engine.stats.TunnelStats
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

        binding.btnToggle.setOnClickListener {
            if (TunnelStats.isStarting) return@setOnClickListener
            if (TunnelStats.isRunning) {
                stopTunnelService()
            } else {
                ensureNotificationPermissionAndStart()
            }
        }

        binding.btnWifiDirect.setOnClickListener {
            if (WifiDirectController.state.active) {
                WifiDirectController.stopGroup()
            } else {
                ensureWifiDirectPermissionAndStart()
            }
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

    private fun startTunnelService() {
        val port = binding.etPort.text?.toString()?.trim()?.toIntOrNull()
            ?.takeIf { it in 1024..65535 }
            ?: TunnelForegroundService.DEFAULT_PORT

        val intent = Intent(this, TunnelForegroundService::class.java).apply {
            action = TunnelForegroundService.ACTION_START
            putExtra(TunnelForegroundService.EXTRA_PORT, port)
            putExtra(TunnelForegroundService.EXTRA_NETWORK_MODE, selectedNetworkMode().name)
        }
        ContextCompat.startForegroundService(this, intent)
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
        binding.tvTotal.text = "Total TX: ${formatBytes(snap.totalTxBytes)}  |  RX: ${formatBytes(snap.totalRxBytes)}"
        binding.btnToggle.text = when {
            snap.running -> getString(R.string.action_stop)
            isBusy -> getString(R.string.status_starting)
            else -> getString(R.string.action_start)
        }
        binding.btnToggle.isEnabled = !isBusy
        binding.etPort.isEnabled = !snap.running && !isBusy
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
    }

    private fun formatBytes(bytes: Long): String {
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            gb >= 1.0 -> String.format(Locale.US, "%.2f GB", gb)
            mb >= 1.0 -> String.format(Locale.US, "%.2f MB", mb)
            kb >= 1.0 -> String.format(Locale.US, "%.1f KB", kb)
            else -> "$bytes B"
        }
    }
}
