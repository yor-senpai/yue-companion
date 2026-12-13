package com.uacompanion.riko

import android.os.Build
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Tracks real per-stage latency timings and rendering frame-drop metrics across
 * Wake Word, Gemini Live WebSocket, Gemini REST Text/Vision, Command Execution, and Screen OCR.
 */
object PipelineMetricsTracker {

    private val stageMs = ConcurrentHashMap<String, Long>()
    private val lastUpdatedMs = ConcurrentHashMap<String, Long>()
    private val duplicatedErrorsBlocked = AtomicLong(0L)

    // Deduplication window for repeated identical errors
    private val errorLock = Any()
    private var lastErrorMessage = ""
    private var lastErrorTimestampMs = 0L

    fun recordStageLatency(stageKey: String, durationMs: Long) {
        val clamped = durationMs.coerceAtLeast(0L)
        stageMs[stageKey] = clamped
        lastUpdatedMs[stageKey] = System.currentTimeMillis()
    }

    fun getStageLatency(stageKey: String): Long = stageMs[stageKey] ?: -1L

    fun shouldEmitError(message: String, windowMs: Long = 8000L): Boolean {
        val norm = message.trim()
        if (norm.isBlank()) return false
        val now = System.currentTimeMillis()
        synchronized(errorLock) {
            if (norm.equals(lastErrorMessage, ignoreCase = true) &&
                (now - lastErrorTimestampMs) < windowMs
            ) {
                duplicatedErrorsBlocked.incrementAndGet()
                return false
            }
            lastErrorMessage = norm
            lastErrorTimestampMs = now
            return true
        }
    }

    fun resetErrorDeduplicator() {
        synchronized(errorLock) {
            lastErrorMessage = ""
            lastErrorTimestampMs = 0L
        }
    }

    fun formatSummary(): String {
        fun fmt(key: String): String {
            val v = stageMs[key] ?: return "—"
            return "${v}ms"
        }
        return "RTT=${fmt("gemini_rtt")} | TextAPI=${fmt("text_api")} | " +
            "WS=${fmt("ws_connect")} | 1stAudio=${fmt("live_first_audio")} | " +
            "Tool=${fmt("tool_exec")} | OCR=${fmt("screen_ocr")} | Wake=${fmt("wake_detect")} " +
            "(SuppressedDupErr=${duplicatedErrorsBlocked.get()})"
    }

    fun readCpuHardwareSummary(): String {
        val abis = Build.SUPPORTED_ABIS?.take(2)?.joinToString(",").orEmpty().ifBlank { "unknown" }
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.takeIf { it.isNotBlank() && it != Build.UNKNOWN }
        } else {
            null
        }
        val procName = try {
            val cpuFile = File("/proc/cpuinfo")
            if (cpuFile.canRead()) {
                cpuFile.useLines { lines ->
                    lines.firstOrNull {
                        it.startsWith("Hardware", ignoreCase = true) ||
                            it.startsWith("model name", ignoreCase = true)
                    }?.substringAfter(':')?.trim()
                }
            } else null
        } catch (_: Exception) {
            null
        }
        val label = listOfNotNull(soc, procName, Build.HARDWARE.takeIf { it.isNotBlank() })
            .distinct()
            .firstOrNull() ?: "ARM"
        return String.format(
            Locale.US,
            "%s (%d cores, %s)",
            label,
            Runtime.getRuntime().availableProcessors(),
            abis
        )
    }
}
