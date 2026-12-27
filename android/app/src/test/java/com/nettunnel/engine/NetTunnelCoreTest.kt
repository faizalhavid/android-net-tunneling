package com.nettunnel.engine

import com.nettunnel.engine.network.ShareConfigHelper
import com.nettunnel.engine.proxy.BandwidthPacer
import com.nettunnel.engine.proxy.BufferPool
import com.nettunnel.engine.stats.SessionReport
import com.nettunnel.engine.stats.TunnelStats
import com.nettunnel.engine.stats.UsageReportFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NetTunnelCoreTest {

    @Test
    fun bufferPoolReusesExactSizedBuffer() {
        val buf = BufferPool.borrow()
        assertEquals(BufferPool.BUFFER_SIZE, buf.size)
        BufferPool.release(buf)
        val borrowedAgain = BufferPool.borrow()
        assertSame(buf, borrowedAgain)
    }

    @Test
    fun tunnelStatsPreventsNegativeCountersAcrossEpochs() {
        TunnelStats.reset()
        val oldEpoch = TunnelStats.incrementTcp()
        assertEquals(1, TunnelStats.activeTcp.get())

        TunnelStats.reset()
        assertEquals(0, TunnelStats.activeTcp.get())

        // Stale decrement from previous session must be ignored.
        TunnelStats.decrementTcp(oldEpoch)
        assertEquals(0, TunnelStats.activeTcp.get())
    }

    @Test
    fun usageReportFormatterSummarizesSessions() {
        val r1 = SessionReport(
            startedAtMs = 1_000L,
            endedAtMs = 61_000L,
            durationSec = 60L,
            networkMode = "AUTO",
            networkLabel = "Cellular (rmnet)",
            transportHint = "WiFi Direct (5 GHz)",
            txBytes = 1_000_000L,
            rxBytes = 10_000_000L,
            avgRxMbps = 1.33,
            peakRxMbps = 18.5,
            peakTxMbps = 2.1,
            totalTcpSessions = 40L,
            totalUdpSessions = 120L,
            batteryTempStartC = 34.0f,
            batteryTempMaxC = 39.5f
        )
        val r2 = r1.copy(rxBytes = 5_000_000L, peakRxMbps = 26.2, batteryTempMaxC = 41.0f)

        val summary = UsageReportFormatter.summarize(listOf(r1, r2))
        assertEquals(2, summary.sessionCount)
        assertEquals(15_000_000L, summary.totalRxBytes)
        assertEquals(26.2, summary.maxPeakRxMbps, 0.01)
        assertEquals(41.0f, summary.maxTempC, 0.01f)

        val text = UsageReportFormatter.formatReportText(listOf(r1, r2))
        assertTrue(text.contains("2 sesi"))
        assertTrue(text.contains("WiFi Direct (5 GHz)"))
    }

    @Test
    fun bandwidthPacerSelectsTighterEffectiveLimit() {
        BandwidthPacer.manualLimitMbps = 0.0
        BandwidthPacer.thermalLimitMbps = 0.0
        assertEquals(0.0, BandwidthPacer.effectiveLimitMbps(), 0.01)

        BandwidthPacer.manualLimitMbps = 15.0
        assertEquals(15.0, BandwidthPacer.effectiveLimitMbps(), 0.01)

        BandwidthPacer.thermalLimitMbps = 6.0
        assertEquals(6.0, BandwidthPacer.effectiveLimitMbps(), 0.01)

        BandwidthPacer.manualLimitMbps = 0.0
        BandwidthPacer.thermalLimitMbps = 0.0
    }

    @Test
    fun tunnelStatsTracksMaxConcurrentAndDropTelemetry() {
        TunnelStats.reset()
        val e1 = TunnelStats.incrementTcp()
        val e2 = TunnelStats.incrementTcp()
        TunnelStats.decrementTcp(e1)
        TunnelStats.decrementTcp(e2)
        TunnelStats.failedConnects.incrementAndGet()
        TunnelStats.capRejects.incrementAndGet()
        TunnelStats.networkLostEvents.incrementAndGet()

        val report = TunnelStats.buildSessionReport("USB")
        assertEquals(2, report.maxConcurrentTcp)
        assertEquals(2L, report.totalTcpSessions)
        assertEquals(1L, report.failedConnects)
        assertEquals(1L, report.capRejects)
        assertEquals(1L, report.networkLostEvents)
        assertFalse(report.throttlingSuspected)
    }

    @Test
    fun tunnelStatsFlagsAlreadyThrottledSession() {
        TunnelStats.reset()
        TunnelStats.sessionStartedAtMs = System.currentTimeMillis() - 600_000L // 10 min
        repeat(100) {
            val e = TunnelStats.incrementTcp()
            TunnelStats.decrementTcp(e)
        }
        repeat(90) { TunnelStats.failedConnects.incrementAndGet() }
        TunnelStats.peakRxMbps = 0.45

        val report = TunnelStats.buildSessionReport("WiFi Direct (5 GHz)")
        assertTrue(report.throttlingSuspected)
    }

    @Test
    fun shareConfigHelperFormatsWifiAndSocksUri() {
        val wifi = ShareConfigHelper.buildWifiQrPayload("DIRECT-NT-NetTunnel", "Pass:1;2")
        assertEquals("WIFI:T:WPA;S:DIRECT-NT-NetTunnel;P:Pass\\:1\\;2;;", wifi)
        assertEquals("socks://192.168.49.1:1080#NetTunnel", ShareConfigHelper.buildSocksUri("192.168.49.1", 1080))
    }
}
