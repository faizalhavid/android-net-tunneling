package com.nettunnel.engine.proxy

/**
 * Lightweight token-bucket rate pacer shared across download streams.
 * - `limitMbps <= 0.0`: disabled (unlimited full speed).
 * - Useful for keeping modem temperature down and avoiding bufferbloat during huge downloads.
 */
object BandwidthPacer {

    @Volatile
    var manualLimitMbps: Double = 0.0

    @Volatile
    var thermalLimitMbps: Double = 0.0

    @Volatile
    private var tokensBytes: Double = 0.0

    @Volatile
    private var lastRefillNs: Long = System.nanoTime()

    private val lock = Any()

    fun effectiveLimitMbps(): Double {
        val manual = manualLimitMbps
        val thermal = thermalLimitMbps
        return when {
            manual > 0.0 && thermal > 0.0 -> minOf(manual, thermal)
            manual > 0.0 -> manual
            thermal > 0.0 -> thermal
            else -> 0.0
        }
    }

    fun acquire(bytes: Int) {
        val limitMbps = effectiveLimitMbps()
        if (limitMbps <= 0.0 || bytes <= 0) return

        val bytesPerSec = (limitMbps * 1_000_000.0) / 8.0
        val burstCapacity = bytesPerSec * 0.25 // Allow 250ms micro-burst for responsiveness.

        var sleepMs = 0L
        synchronized(lock) {
            val now = System.nanoTime()
            val elapsedSec = ((now - lastRefillNs).coerceAtLeast(0L)) / 1_000_000_000.0
            lastRefillNs = now

            tokensBytes = (tokensBytes + elapsedSec * bytesPerSec).coerceAtMost(burstCapacity)
            tokensBytes -= bytes.toDouble()

            if (tokensBytes < 0.0) {
                val deficitSec = (-tokensBytes) / bytesPerSec
                sleepMs = (deficitSec * 1000.0).toLong().coerceIn(1L, 250L)
            }
        }

        if (sleepMs > 0L) {
            try {
                Thread.sleep(sleepMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }
}
