package com.nettunnel.engine.stats

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class StatsSnapshot(
    val running: Boolean,
    val port: Int,
    val networkLabel: String,
    val activeTcp: Int,
    val activeUdp: Int,
    val totalTxBytes: Long,
    val totalRxBytes: Long,
    val txMbps: Double,
    val rxMbps: Double
)

object TunnelStats {
    val activeTcp = AtomicInteger(0)
    val activeUdp = AtomicInteger(0)
    val totalTxBytes = AtomicLong(0L)
    val totalRxBytes = AtomicLong(0L)

    @Volatile
    var isRunning: Boolean = false

    @Volatile
    var isStarting: Boolean = false

    @Volatile
    var lastError: String? = null

    @Volatile
    var listenPort: Int = 1080

    @Volatile
    var activeNetworkLabel: String = "None"

    private var lastSampleTimeMs: Long = System.currentTimeMillis()
    private var lastTxBytes: Long = 0L
    private var lastRxBytes: Long = 0L

    @Volatile
    var sessionEpoch: Long = 0L

    fun incrementTcp(): Long {
        activeTcp.incrementAndGet()
        return sessionEpoch
    }

    fun decrementTcp(epoch: Long) {
        if (epoch == sessionEpoch) {
            activeTcp.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
    }

    fun incrementUdp(): Long {
        activeUdp.incrementAndGet()
        return sessionEpoch
    }

    fun decrementUdp(epoch: Long) {
        if (epoch == sessionEpoch) {
            activeUdp.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
    }

    fun reset() {
        sessionEpoch++
        activeTcp.set(0)
        activeUdp.set(0)
        totalTxBytes.set(0L)
        totalRxBytes.set(0L)
        lastError = null
        lastSampleTimeMs = System.currentTimeMillis()
        lastTxBytes = 0L
        lastRxBytes = 0L
    }

    fun snapshot(): StatsSnapshot {
        val now = System.currentTimeMillis()
        val elapsedSec = ((now - lastSampleTimeMs).coerceAtLeast(1L)) / 1000.0
        val currentTx = totalTxBytes.get()
        val currentRx = totalRxBytes.get()

        val txMbps = ((currentTx - lastTxBytes).coerceAtLeast(0L) * 8.0) / (elapsedSec * 1_000_000.0)
        val rxMbps = ((currentRx - lastRxBytes).coerceAtLeast(0L) * 8.0) / (elapsedSec * 1_000_000.0)

        lastSampleTimeMs = now
        lastTxBytes = currentTx
        lastRxBytes = currentRx

        return StatsSnapshot(
            running = isRunning,
            port = listenPort,
            networkLabel = activeNetworkLabel,
            activeTcp = activeTcp.get(),
            activeUdp = activeUdp.get(),
            totalTxBytes = currentTx,
            totalRxBytes = currentRx,
            txMbps = txMbps,
            rxMbps = rxMbps
        )
    }
}
