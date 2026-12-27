package com.nettunnel.engine.stats

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SessionReport(
    val startedAtMs: Long,
    val endedAtMs: Long,
    val durationSec: Long,
    val networkMode: String,
    val networkLabel: String,
    val transportHint: String,
    val txBytes: Long,
    val rxBytes: Long,
    val avgRxMbps: Double,
    val peakRxMbps: Double,
    val peakTxMbps: Double,
    val totalTcpSessions: Long,
    val totalUdpSessions: Long,
    val maxConcurrentTcp: Int = 0,
    val maxConcurrentUdp: Int = 0,
    val failedConnects: Long = 0L,
    val capRejects: Long = 0L,
    val networkLostEvents: Long = 0L,
    val throttlingSuspected: Boolean = false,
    val batteryTempStartC: Float,
    val batteryTempMaxC: Float
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("startedAtMs", startedAtMs)
        put("endedAtMs", endedAtMs)
        put("durationSec", durationSec)
        put("networkMode", networkMode)
        put("networkLabel", networkLabel)
        put("transportHint", transportHint)
        put("txBytes", txBytes)
        put("rxBytes", rxBytes)
        put("avgRxMbps", avgRxMbps)
        put("peakRxMbps", peakRxMbps)
        put("peakTxMbps", peakTxMbps)
        put("totalTcpSessions", totalTcpSessions)
        put("totalUdpSessions", totalUdpSessions)
        put("maxConcurrentTcp", maxConcurrentTcp)
        put("maxConcurrentUdp", maxConcurrentUdp)
        put("failedConnects", failedConnects)
        put("capRejects", capRejects)
        put("networkLostEvents", networkLostEvents)
        put("throttlingSuspected", throttlingSuspected)
        put("batteryTempStartC", batteryTempStartC.toDouble())
        put("batteryTempMaxC", batteryTempMaxC.toDouble())
    }

    companion object {
        fun fromJson(obj: JSONObject): SessionReport = SessionReport(
            startedAtMs = obj.optLong("startedAtMs"),
            endedAtMs = obj.optLong("endedAtMs"),
            durationSec = obj.optLong("durationSec"),
            networkMode = obj.optString("networkMode", "AUTO"),
            networkLabel = obj.optString("networkLabel", "Unknown"),
            transportHint = obj.optString("transportHint", "USB / LAN"),
            txBytes = obj.optLong("txBytes"),
            rxBytes = obj.optLong("rxBytes"),
            avgRxMbps = obj.optDouble("avgRxMbps", 0.0),
            peakRxMbps = obj.optDouble("peakRxMbps", 0.0),
            peakTxMbps = obj.optDouble("peakTxMbps", 0.0),
            totalTcpSessions = obj.optLong("totalTcpSessions"),
            totalUdpSessions = obj.optLong("totalUdpSessions"),
            maxConcurrentTcp = obj.optInt("maxConcurrentTcp", 0),
            maxConcurrentUdp = obj.optInt("maxConcurrentUdp", 0),
            failedConnects = obj.optLong("failedConnects", 0L),
            capRejects = obj.optLong("capRejects", 0L),
            networkLostEvents = obj.optLong("networkLostEvents", 0L),
            throttlingSuspected = obj.optBoolean("throttlingSuspected", false),
            batteryTempStartC = obj.optDouble("batteryTempStartC", 0.0).toFloat(),
            batteryTempMaxC = obj.optDouble("batteryTempMaxC", 0.0).toFloat()
        )
    }
}

data class UsageSummary(
    val sessionCount: Int,
    val totalTxBytes: Long,
    val totalRxBytes: Long,
    val totalDurationSec: Long,
    val maxPeakRxMbps: Double,
    val maxTempC: Float
)

object UsageReportFormatter {
    fun summarize(reports: List<SessionReport>): UsageSummary {
        var tx = 0L
        var rx = 0L
        var dur = 0L
        var peakRx = 0.0
        var maxTemp = 0f
        for (r in reports) {
            tx += r.txBytes
            rx += r.rxBytes
            dur += r.durationSec
            if (r.peakRxMbps > peakRx) peakRx = r.peakRxMbps
            if (r.batteryTempMaxC > maxTemp) maxTemp = r.batteryTempMaxC
        }
        return UsageSummary(
            sessionCount = reports.size,
            totalTxBytes = tx,
            totalRxBytes = rx,
            totalDurationSec = dur,
            maxPeakRxMbps = peakRx,
            maxTempC = maxTemp
        )
    }

    fun formatBytes(bytes: Long): String {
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

    fun formatDuration(sec: Long): String {
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return when {
            h > 0 -> String.format(Locale.US, "%dh %02dm", h, m)
            m > 0 -> String.format(Locale.US, "%dm %02ds", m, s)
            else -> "${s}s"
        }
    }

    fun formatReportText(reports: List<SessionReport>): String {
        if (reports.isEmpty()) return "Belum ada laporan sesi tersimpan.\nMulai dan hentikan server untuk menyimpan ringkasan sesi."
        val summary = summarize(reports)
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val sb = StringBuilder()
        sb.appendLine("=== Ringkasan Total (${summary.sessionCount} sesi) ===")
        sb.appendLine("Total TX: ${formatBytes(summary.totalTxBytes)} | RX: ${formatBytes(summary.totalRxBytes)}")
        sb.appendLine("Durasi Total: ${formatDuration(summary.totalDurationSec)}")
        sb.appendLine(String.format(Locale.US, "Peak RX: %.2f Mbps | Max Temp: %.1f°C", summary.maxPeakRxMbps, summary.maxTempC))
        sb.appendLine()
        sb.appendLine("=== Riwayat Sesi Terbaru ===")
        for (r in reports.take(20)) {
            val ts = df.format(Date(r.startedAtMs))
            sb.appendLine("• $ts (${formatDuration(r.durationSec)})")
            sb.appendLine("  ${r.transportHint} • ${r.networkLabel}")
            sb.appendLine(
                String.format(
                    Locale.US,
                    "  TX %s | RX %s | Avg %.2f Mbps | Peak %.2f Mbps",
                    formatBytes(r.txBytes),
                    formatBytes(r.rxBytes),
                    r.avgRxMbps,
                    r.peakRxMbps
                )
            )
            sb.appendLine(
                String.format(
                    Locale.US,
                    "  TCP: %d (max %d) | UDP: %d (max %d)",
                    r.totalTcpSessions,
                    r.maxConcurrentTcp,
                    r.totalUdpSessions,
                    r.maxConcurrentUdp
                )
            )
            sb.appendLine(
                String.format(
                    Locale.US,
                    "  Fail: %d | CapRej: %d | NetLost: %d | Temp: %.1f→%.1f°C%s",
                    r.failedConnects,
                    r.capRejects,
                    r.networkLostEvents,
                    r.batteryTempStartC,
                    r.batteryTempMaxC,
                    if (r.throttlingSuspected) " | [Drop Suspected]" else ""
                )
            )
        }
        return sb.toString().trimEnd()
    }
}

/**
 * Non-realtime session usage store backed by a single JSON file in app internal storage.
 * Keeps up to 100 recent sessions for offline analysis and export.
 */
object UsageReportStore {
    private const val FILE_NAME = "usage_reports.json"
    private const val MAX_REPORTS = 100
    private val lock = Any()

    fun saveSession(context: Context, report: SessionReport) {
        if (report.durationSec < 1 && report.txBytes == 0L && report.rxBytes == 0L) return
        synchronized(lock) {
            val existing = loadAllLocked(context).toMutableList()
            existing.add(0, report)
            val trimmed = existing.take(MAX_REPORTS)
            writeAllLocked(context, trimmed)
        }
    }

    fun loadAll(context: Context): List<SessionReport> = synchronized(lock) {
        loadAllLocked(context)
    }

    fun clear(context: Context) = synchronized(lock) {
        runCatching { reportFile(context).delete() }
    }

    fun exportJsonString(context: Context): String = synchronized(lock) {
        val file = reportFile(context)
        if (file.exists()) file.readText() else "[]"
    }

    private fun reportFile(context: Context): File =
        File(context.applicationContext.filesDir, FILE_NAME)

    private fun loadAllLocked(context: Context): List<SessionReport> {
        val file = reportFile(context)
        if (!file.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText())
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    add(SessionReport.fromJson(arr.getJSONObject(i)))
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun writeAllLocked(context: Context, reports: List<SessionReport>) {
        val arr = JSONArray()
        for (r in reports) arr.put(r.toJson())
        runCatching { reportFile(context).writeText(arr.toString(2)) }
    }
}
