package com.nettunnel.engine.network

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log

data class WifiDirectState(
    val active: Boolean = false,
    val status: String = "Stopped",
    val ssid: String = "-",
    val passphrase: String = "-",
    val ownerIp: String = "192.168.49.1",
    val clientCount: Int = 0,
    val bandLabel: String = "-"
)

/**
 * Manages a WiFi Direct (P2P) Group Owner so clients (PC / Linux) can connect
 * directly over WiFi without USB / `adb forward` and use native UDP ASSOCIATE.
 */
object WifiDirectController {

    private const val TAG = "WifiDirectController"

    @Volatile
    var state: WifiDirectState = WifiDirectState()
        private set

    private var p2pManager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null
    private var appContext: Context? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun ensureInitialized(context: Context): Boolean {
        val ctx = context.applicationContext
        appContext = ctx
        if (p2pManager == null) {
            p2pManager = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        }
        val mgr = p2pManager ?: return false
        if (channel == null) {
            channel = mgr.initialize(ctx, Looper.getMainLooper()) {
                Log.w(TAG, "WiFi P2P channel disconnected")
            }
        }
        return channel != null
    }

    @SuppressLint("MissingPermission")
    fun startGroup(context: Context) {
        if (!ensureInitialized(context)) {
            state = WifiDirectState(active = false, status = "Error: WiFi P2P not supported")
            return
        }
        val mgr = p2pManager ?: return
        val ch = channel ?: return
        val ctx = appContext ?: return

        val wifiMgr = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wifiMgr != null && !wifiMgr.isWifiEnabled) {
            state = WifiDirectState(active = false, status = "Enable WiFi & GPS on phone first")
            return
        }

        registerReceiverIfNeeded(ctx)
        state = state.copy(active = false, status = "Creating group (5 GHz preferred)…")

        // Remove any stale group first, then wait briefly so Samsung/One UI P2P stack isn't BUSY.
        mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                mainHandler.postDelayed({ doCreateGroup(mgr, ch, try5Ghz = true) }, 500L)
            }

            override fun onFailure(reason: Int) {
                mainHandler.postDelayed({ doCreateGroup(mgr, ch, try5Ghz = true) }, 300L)
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun doCreateGroup(mgr: WifiP2pManager, ch: WifiP2pManager.Channel, try5Ghz: Boolean) {
        if (try5Ghz && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val config = try {
                WifiP2pConfig.Builder()
                    .setNetworkName("DIRECT-NT-NetTunnel")
                    .setPassphrase("NetTunnel5G")
                    .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                    .build()
            } catch (t: Throwable) {
                Log.w(TAG, "5 GHz WifiP2pConfig unsupported: ${t.message}")
                null
            }

            if (config != null) {
                mgr.createGroup(ch, config, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        Log.i(TAG, "WiFi Direct 5 GHz group created")
                        state = state.copy(active = true, status = "Active (5 GHz)")
                        refreshGroupInfo()
                    }

                    override fun onFailure(reason: Int) {
                        Log.w(TAG, "5 GHz createGroup failed (${reasonToString(reason)}); falling back to default band")
                        state = state.copy(status = "5 GHz unavailable, trying default band…")
                        mainHandler.postDelayed({ doCreateGroup(mgr, ch, try5Ghz = false) }, 400L)
                    }
                })
                return
            }
        }

        mgr.createGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.i(TAG, "WiFi Direct default-band group created")
                state = state.copy(active = true, status = "Active (loading info…)")
                refreshGroupInfo()
            }

            override fun onFailure(reason: Int) {
                val msg = reasonToString(reason)
                Log.e(TAG, "createGroup failed: $msg ($reason)")
                state = WifiDirectState(active = false, status = "Error: $msg")
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun refreshGroupInfo() {
        val mgr = p2pManager ?: return
        val ch = channel ?: return

        mgr.requestGroupInfo(ch) { group: WifiP2pGroup? ->
            if (group != null) {
                val freq = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) group.frequency else 0
                val band = when {
                    freq >= 5000 -> "5 GHz ($freq MHz)"
                    freq in 2400..2500 -> "2.4 GHz ($freq MHz)"
                    else -> "Auto"
                }
                state = state.copy(
                    active = true,
                    status = "Active ($band)",
                    ssid = group.networkName ?: "-",
                    passphrase = group.passphrase ?: "-",
                    clientCount = group.clientList?.size ?: 0,
                    bandLabel = band
                )
            }
        }

        mgr.requestConnectionInfo(ch) { info: WifiP2pInfo? ->
            val ip = info?.groupOwnerAddress?.hostAddress
            if (!ip.isNullOrBlank()) {
                state = state.copy(ownerIp = ip)
            }
        }
    }

    fun stopGroup() {
        val mgr = p2pManager
        val ch = channel
        unregisterReceiver()

        if (mgr != null && ch != null) {
            mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    Log.i(TAG, "WiFi Direct group removed")
                    state = WifiDirectState()
                }

                override fun onFailure(reason: Int) {
                    Log.w(TAG, "removeGroup failed: ${reasonToString(reason)}")
                    state = WifiDirectState()
                }
            })
        } else {
            state = WifiDirectState()
        }
    }

    private fun registerReceiverIfNeeded(ctx: Context) {
        if (receiver != null) return
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
        }
        val rcv = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                        if (state.active) refreshGroupInfo()
                    }

                    WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                        val p2pState = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                        if (p2pState != WifiP2pManager.WIFI_P2P_STATE_ENABLED && state.active) {
                            state = WifiDirectState(active = false, status = "WiFi disabled")
                        }
                    }
                }
            }
        }
        receiver = rcv
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ctx.registerReceiver(rcv, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            ctx.registerReceiver(rcv, filter)
        }
    }

    private fun unregisterReceiver() {
        val ctx = appContext ?: return
        val rcv = receiver ?: return
        runCatching { ctx.unregisterReceiver(rcv) }
        receiver = null
    }

    private fun reasonToString(reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "P2P unsupported"
        WifiP2pManager.BUSY -> "Busy (retry in a moment)"
        WifiP2pManager.ERROR -> "Internal error (enable WiFi & Location)"
        else -> "Code $reason"
    }
}
