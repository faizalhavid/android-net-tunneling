package com.nettunnel.engine.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.nettunnel.engine.stats.TunnelStats
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket

enum class NetworkMode(val label: String) {
    AUTO("Auto (Cellular -> Default)"),
    CELLULAR_ONLY("Cellular Only"),
    DEFAULT_ACTIVE("Default Active (WiFi Share)");

    companion object {
        fun fromName(name: String?): NetworkMode =
            entries.firstOrNull { it.name == name } ?: AUTO
    }
}

/**
 * Handles outgoing socket binding with safe fallback:
 * - AUTO: prefers TRANSPORT_CELLULAR, falls back to activeNetwork when unavailable (e.g., WiFi Share, no SIM, emulator).
 * - CELLULAR_ONLY: strictly binds to TRANSPORT_CELLULAR.
 * - DEFAULT_ACTIVE: uses activeNetwork directly.
 */
class NetworkBinder(context: Context) {

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    @Volatile
    private var cellularCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var boundNetwork: Network? = null

    @Volatile
    var mode: NetworkMode = NetworkMode.AUTO
        private set

    suspend fun bind(targetMode: NetworkMode): String {
        unbind()
        mode = targetMode

        return when (targetMode) {
            NetworkMode.DEFAULT_ACTIVE -> {
                val active = connectivityManager.activeNetwork
                boundNetwork = active
                describeNetwork(active, fallbackLabel = "Default (OS Routing)")
            }

            NetworkMode.CELLULAR_ONLY -> {
                val cellular = requestCellularNetwork(timeoutMs = 3_500L)
                if (cellular != null) {
                    boundNetwork = cellular
                    describeNetwork(cellular, fallbackLabel = "Cellular")
                } else {
                    throw IOException("Cellular network is unavailable (CELLULAR_ONLY mode).")
                }
            }

            NetworkMode.AUTO -> {
                val cellular = requestCellularNetwork(timeoutMs = 2_500L)
                if (cellular != null) {
                    boundNetwork = cellular
                    describeNetwork(cellular, fallbackLabel = "Cellular")
                } else {
                    val active = connectivityManager.activeNetwork
                    boundNetwork = active
                    Log.w(TAG, "Cellular unavailable; falling back to activeNetwork=$active")
                    "Fallback: ${describeNetwork(active, fallbackLabel = "Default (OS Routing)")}"
                }
            }
        }
    }

    private suspend fun requestCellularNetwork(timeoutMs: Long): Network? {
        val deferred = CompletableDeferred<Network?>()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (mode != NetworkMode.DEFAULT_ACTIVE) {
                    boundNetwork = network
                    TunnelStats.activeNetworkLabel = describeNetwork(network, fallbackLabel = "Cellular")
                }
                if (!deferred.isCompleted) {
                    deferred.complete(network)
                }
            }

            override fun onLost(network: Network) {
                TunnelStats.networkLostEvents.incrementAndGet()
                if (boundNetwork == network) {
                    Log.w(TAG, "Cellular network lost: $network")
                    boundNetwork = if (mode == NetworkMode.AUTO) {
                        val fallback = connectivityManager.activeNetwork
                        TunnelStats.activeNetworkLabel = if (fallback != null) {
                            "Reconnecting (${describeNetwork(fallback, "Default")})"
                        } else {
                            "Cellular lost (reconnecting…)"
                        }
                        fallback
                    } else {
                        TunnelStats.activeNetworkLabel = "Cellular lost (waiting…)"
                        null
                    }
                }
            }

            override fun onUnavailable() {
                if (!deferred.isCompleted) {
                    deferred.complete(null)
                }
            }
        }

        cellularCallback = callback
        return try {
            connectivityManager.requestNetwork(request, callback)
            val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
            if (result == null) {
                runCatching { connectivityManager.unregisterNetworkCallback(callback) }
                cellularCallback = null
            }
            result
        } catch (t: Throwable) {
            Log.w(TAG, "requestCellularNetwork failed: ${t.message}")
            runCatching { connectivityManager.unregisterNetworkCallback(callback) }
            cellularCallback = null
            null
        }
    }

    fun bindSocket(socket: Socket) {
        val net = currentNetwork()
        if (net != null) {
            net.bindSocket(socket)
        }
    }

    fun bindDatagramSocket(socket: DatagramSocket) {
        val net = currentNetwork()
        if (net != null) {
            net.bindSocket(socket)
        }
    }

    fun resolveHost(host: String): InetAddress {
        val net = currentNetwork()
        return if (net != null) {
            try {
                net.getByName(host)
            } catch (_: Throwable) {
                InetAddress.getByName(host)
            }
        } else {
            InetAddress.getByName(host)
        }
    }

    private fun currentNetwork(): Network? {
        val existing = boundNetwork
        if (existing != null) return existing
        return if (mode == NetworkMode.CELLULAR_ONLY) {
            null
        } else {
            connectivityManager.activeNetwork
        }
    }

    private fun describeNetwork(network: Network?, fallbackLabel: String): String {
        if (network == null) return fallbackLabel
        val caps = connectivityManager.getNetworkCapabilities(network) ?: return fallbackLabel
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Cellular (rmnet)"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi (wlan)"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> fallbackLabel
        }
    }

    fun unbind() {
        val cb = cellularCallback
        cellularCallback = null
        if (cb != null) {
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
        }
        boundNetwork = null
    }

    companion object {
        private const val TAG = "NetworkBinder"
    }
}
