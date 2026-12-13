package com.uacompanion.riko

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PowerManager

enum class CapabilityTier(val label: String) {
    HIGH("High capability"),
    MEDIUM("Medium capability"),
    LOW("Low capability")
}

data class ThermalInfo(
    val label: String,
    val severity: Int
)

data class DeviceCapabilityInfo(
    val deviceModel: String,
    val androidVersion: String,
    val cpuSummary: String,
    val totalRamMb: Long,
    val availableRamMb: Long,
    val appRamMb: Long,
    val isLowMemory: Boolean,
    val memoryClassMb: Int,
    val largeMemoryClassMb: Int,
    val cpuCores: Int,
    val maxWebGlTextureSize: Int,
    val gpuRenderer: String,
    val thermalLabel: String,
    val thermalSeverity: Int,
    val tier: CapabilityTier
)

object DeviceCapability {

    fun readThermalStatus(context: Context): ThermalInfo {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return ThermalInfo("N/A (<Android 10)", 0)
        }
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            when (pm?.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_NONE -> ThermalInfo("Cool (Nominal)", 0)
                PowerManager.THERMAL_STATUS_LIGHT -> ThermalInfo("Warm (Light)", 1)
                PowerManager.THERMAL_STATUS_MODERATE -> ThermalInfo("Moderate", 2)
                PowerManager.THERMAL_STATUS_SEVERE -> ThermalInfo("Severe Throttling", 3)
                PowerManager.THERMAL_STATUS_CRITICAL,
                PowerManager.THERMAL_STATUS_EMERGENCY,
                PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalInfo("Critical Hot", 4)
                else -> ThermalInfo("Normal", 0)
            }
        } catch (_: Exception) {
            ThermalInfo("Unavailable", 0)
        }
    }

    fun readAppMemoryMb(): Long {
        val rt = Runtime.getRuntime()
        val dalvikUsed = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
        val nativeAllocated = Debug.getNativeHeapAllocatedSize().coerceAtLeast(0L)
        return (dalvikUsed + nativeAllocated) / (1024L * 1024L)
    }

    fun inspect(
        context: Context,
        maxWebGlTextureSize: Int = 2048,
        gpuRenderer: String = "Android WebGL"
    ): DeviceCapabilityInfo {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)

        val totalMb = memInfo.totalMem / (1024L * 1024L)
        val availMb = memInfo.availMem / (1024L * 1024L)
        val appMb = readAppMemoryMb()
        val memClass = am.memoryClass
        val largeMemClass = am.largeMemoryClass
        val cores = Runtime.getRuntime().availableProcessors()
        val thermal = readThermalStatus(context)

        val tier = classifyCapability(
            totalRamMb = totalMb,
            availableRamMb = availMb,
            isLowMemory = memInfo.lowMemory,
            memoryClassMb = memClass,
            cpuCores = cores,
            maxTextureSize = maxWebGlTextureSize
        )

        val mfg = Build.MANUFACTURER?.trim().orEmpty()
        val mdl = Build.MODEL?.trim().orEmpty()
        val deviceModel = if (mdl.startsWith(mfg, ignoreCase = true)) mdl else "$mfg $mdl".trim()
        val androidVer = "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"
        val cpuSummary = PipelineMetricsTracker.readCpuHardwareSummary()

        return DeviceCapabilityInfo(
            deviceModel = deviceModel.ifBlank { "Android Device" },
            androidVersion = androidVer,
            cpuSummary = cpuSummary,
            totalRamMb = totalMb,
            availableRamMb = availMb,
            appRamMb = appMb,
            isLowMemory = memInfo.lowMemory,
            memoryClassMb = memClass,
            largeMemoryClassMb = largeMemClass,
            cpuCores = cores,
            maxWebGlTextureSize = maxWebGlTextureSize,
            gpuRenderer = gpuRenderer,
            thermalLabel = thermal.label,
            thermalSeverity = thermal.severity,
            tier = tier
        )
    }

    fun classifyCapability(
        totalRamMb: Long,
        availableRamMb: Long,
        isLowMemory: Boolean,
        memoryClassMb: Int,
        cpuCores: Int,
        maxTextureSize: Int
    ): CapabilityTier {
        if (isLowMemory || availableRamMb < 450L || memoryClassMb < 128 || maxTextureSize < 2048) {
            return CapabilityTier.LOW
        }

        var score = 0
        if (totalRamMb >= 5500L) score += 2 else if (totalRamMb >= 3000L) score += 1
        if (availableRamMb >= 1600L) score += 2 else if (availableRamMb >= 800L) score += 1
        if (memoryClassMb >= 256) score += 1
        if (cpuCores >= 8) score += 1
        if (maxTextureSize >= 4096) score += 1

        return when {
            score >= 5 -> CapabilityTier.HIGH
            score >= 2 -> CapabilityTier.MEDIUM
            else -> CapabilityTier.LOW
        }
    }

    fun shouldWarnForHigh(info: DeviceCapabilityInfo): Boolean {
        return info.tier == CapabilityTier.LOW || info.isLowMemory || info.availableRamMb < 750L
    }
}
