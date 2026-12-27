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
    val maxConcurrentTcp = AtomicInteger(0)
    val maxConcurrentUdp = AtomicInteger(0)
    val totalTcpSessions = AtomicLong(0L)
    val totalUdpSessions = AtomicLong(0L)
    val failedConnects = AtomicLong(0L)
    val capRejects = AtomicLong(0L)
    val networkLostEvents = AtomicLong(0L)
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

    @Volatile
    var activeNetworkMode: String = "AUTO"

    @Volatile
    var sessionStartedAtMs: Long = 0L

    @Volatile
    var peakTxMbps: Double = 0.0

    @Volatile
    var peakRxMbps: Double = 0.0

    @Volatile
    var batteryTempStartC: Float = 0f

    @Volatile
    var batteryTempMaxC: Float = 0f

    private var lastSampleTimeMs: Long = System.currentTimeMillis()
    private var lastTxBytes: Long = 0L
    private var lastRxBytes: Long = 0L

    @Volatile
    var sessionEpoch: Long = 0L

    fun incrementTcp(): Long {
        val current = activeTcp.incrementAndGet()
        maxConcurrentTcp.updateAndGet { maxOf(it, current) }
        totalTcpSessions.incrementAndGet()
        return sessionEpoch
    }

    fun decrementTcp(epoch: Long) {
        if (epoch == sessionEpoch) {
            activeTcp.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
    }

    fun incrementUdp(): Long {
        val current = activeUdp.incrementAndGet()
        maxConcurrentUdp.updateAndGet { maxOf(it, current) }
        totalUdpSessions.incrementAndGet()
        return sessionEpoch
    }

    fun decrementUdp(epoch: Long) {
        if (epoch == sessionEpoch) {
            activeUdp.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
    }

    fun updateBatteryTemp(tempC: Float) {
        if (tempC <= 0f) return
        if (batteryTempStartC <= 0f) batteryTempStartC = tempC
        if (tempC > batteryTempMaxC) batteryTempMaxC = tempC
    }

    fun buildSessionReport(transportHint: String, endedAtMs: Long = System.currentTimeMillis()): SessionReport {
        val start = if (sessionStartedAtMs > 0L) sessionStartedAtMs else endedAtMs
        val durationSec = ((endedAtMs - start) / 1000L).coerceAtLeast(0L)
        val rx = totalRxBytes.get()
        val tx = totalTxBytes.get()
        val avgRxMbps = if (durationSec > 0) (rx * 8.0) / (durationSec * 1_000_000.0) else 0.0
        val effectivePeakRx = maxOf(peakRxMbps, avgRxMbps)
        val totalTcp = totalTcpSessions.get()
        val fails = failedConnects.get()
        val midSessionDrop = durationSec >= 60 && effectivePeakRx >= 5.0 && avgRxMbps < effectivePeakRx * 0.3
        val alreadyThrottled = durationSec >= 300 && effectivePeakRx < 1.0 && totalTcp > 0 && fails > (totalTcp * 0.3)
        val throttlingSuspected = midSessionDrop || alreadyThrottled
        return SessionReport(
            startedAtMs = start,
            endedAtMs = endedAtMs,
            durationSec = durationSec,
            networkMode = activeNetworkMode,
            networkLabel = activeNetworkLabel,
            transportHint = transportHint,
            txBytes = tx,
            rxBytes = rx,
            avgRxMbps = avgRxMbps,
            peakRxMbps = effectivePeakRx,
            peakTxMbps = peakTxMbps,
            totalTcpSessions = totalTcp,
            totalUdpSessions = totalUdpSessions.get(),
            maxConcurrentTcp = maxConcurrentTcp.get(),
            maxConcurrentUdp = maxConcurrentUdp.get(),
            failedConnects = fails,
            capRejects = capRejects.get(),
            networkLostEvents = networkLostEvents.get(),
            throttlingSuspected = throttlingSuspected,
            batteryTempStartC = batteryTempStartC,
            batteryTempMaxC = batteryTempMaxC
        )
    }

    fun reset() {
        sessionEpoch++
        activeTcp.set(0)
        activeUdp.set(0)
        maxConcurrentTcp.set(0)
        maxConcurrentUdp.set(0)
        totalTcpSessions.set(0L)
        totalUdpSessions.set(0L)
        failedConnects.set(0L)
        capRejects.set(0L)
        networkLostEvents.set(0L)
        totalTxBytes.set(0L)
        totalRxBytes.set(0L)
        lastError = null
        sessionStartedAtMs = System.currentTimeMillis()
        peakTxMbps = 0.0
        peakRxMbps = 0.0
        batteryTempStartC = 0f
        batteryTempMaxC = 0f
        lastSampleTimeMs = sessionStartedAtMs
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

        if (isRunning) {
            if (txMbps > peakTxMbps) peakTxMbps = txMbps
            if (rxMbps > peakRxMbps) peakRxMbps = rxMbps
        }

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
