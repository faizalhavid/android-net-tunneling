package com.nettunnel.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.nettunnel.engine.network.NetworkBinder
import com.nettunnel.engine.network.NetworkMode
import com.nettunnel.engine.network.WifiDirectController
import com.nettunnel.engine.proxy.BandwidthPacer
import com.nettunnel.engine.proxy.LocalSetupWebServer
import com.nettunnel.engine.proxy.Socks5Server
import com.nettunnel.engine.settings.AppPreferences
import com.nettunnel.engine.stats.ThermalMonitor
import com.nettunnel.engine.stats.TunnelStats
import com.nettunnel.engine.stats.UsageReportStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

class TunnelForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engineStarting = AtomicBoolean(false)
    @Volatile private var networkBinder: NetworkBinder? = null
    @Volatile private var socks5Server: Socks5Server? = null
    @Volatile private var setupWebServer: LocalSetupWebServer? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEngine()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START, null -> {
                val port = intent?.getIntExtra(EXTRA_PORT, DEFAULT_PORT) ?: DEFAULT_PORT
                val mode = NetworkMode.fromName(intent?.getStringExtra(EXTRA_NETWORK_MODE))
                enterForeground("Starting SOCKS5 on :$port…")
                startEngine(port, mode)
            }
        }
        return START_STICKY
    }

    private fun enterForeground(contentText: String) {
        val notification = buildNotification(contentText)
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
    }

    private fun startEngine(port: Int, mode: NetworkMode) {
        if (TunnelStats.isRunning || !engineStarting.compareAndSet(false, true)) {
            Log.d(TAG, "Ignoring duplicate start request (running=${TunnelStats.isRunning})")
            return
        }

        TunnelStats.isStarting = true
        acquireWakeLock()
        TunnelStats.reset()
        TunnelStats.activeNetworkMode = mode.name
        BandwidthPacer.manualLimitMbps = AppPreferences.getSpeedCapMbps(applicationContext).toDouble()
        BandwidthPacer.thermalLimitMbps = 0.0
        TunnelStats.updateBatteryTemp(ThermalMonitor.readBatteryTempC(applicationContext))
        TunnelStats.activeNetworkLabel = "Binding (${mode.name})…"

        serviceScope.launch {
            var localBinder: NetworkBinder? = null
            var localServer: Socks5Server? = null
            try {
                val binder = NetworkBinder(applicationContext)
                localBinder = binder
                val netLabel = binder.bind(mode)
                networkBinder = binder
                TunnelStats.activeNetworkLabel = netLabel

                val server = Socks5Server(port, binder)
                localServer = server
                server.start()
                socks5Server = server

                val web = LocalSetupWebServer(applicationContext)
                web.start()
                setupWebServer = web

                engineStarting.set(false)
                TunnelStats.isStarting = false
                updateNotification("Listening :$port • $netLabel")
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to start NetTunnel engine: ${e.message}", e)
                runCatching { localServer?.stop() }
                runCatching { localBinder?.unbind() }
                TunnelStats.lastError = e.message ?: e.javaClass.simpleName
                TunnelStats.activeNetworkLabel = "Error: ${TunnelStats.lastError}"
                engineStarting.set(false)
                TunnelStats.isStarting = false
                stopEngine()
                stopSelf()
            }
        }
    }

    private fun stopEngine() {
        val wasRunning = TunnelStats.isRunning
        if (wasRunning) {
            TunnelStats.updateBatteryTemp(ThermalMonitor.readBatteryTempC(applicationContext))
            val wfd = WifiDirectController.state
            val transportHint = if (wfd.active) "WiFi Direct (${wfd.bandLabel})" else "USB / LAN"
            val report = TunnelStats.buildSessionReport(transportHint)
            UsageReportStore.saveSession(applicationContext, report)
        }

        engineStarting.set(false)
        TunnelStats.isStarting = false
        setupWebServer?.stop()
        setupWebServer = null
        socks5Server?.stop()
        socks5Server = null

        WifiDirectController.stopGroup()

        BandwidthPacer.thermalLimitMbps = 0.0

        networkBinder?.unbind()
        networkBinder = null

        releaseWakeLock()
        TunnelStats.isRunning = false
        if (TunnelStats.lastError == null) {
            TunnelStats.activeNetworkLabel = "Stopped"
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NetTunnel::ServerWakeLock").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let {
            if (it.isHeld) {
                runCatching { it.release() }
            }
        }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, TunnelForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.action_stop), stopIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    override fun onDestroy() {
        stopEngine()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "TunnelFGService"
        private const val CHANNEL_ID = "net_tunnel_service"
        private const val NOTIFICATION_ID = 1080

        const val DEFAULT_PORT = 1080
        const val ACTION_START = "com.nettunnel.engine.action.START"
        const val ACTION_STOP = "com.nettunnel.engine.action.STOP"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_NETWORK_MODE = "extra_network_mode"
    }
}
