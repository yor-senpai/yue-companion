package com.uacompanion.riko

import android.app.ActivityManager
import android.content.Context

enum class CapabilityTier(val label: String) {
    HIGH("High capability"),
    MEDIUM("Medium capability"),
    LOW("Low capability")
}

data class DeviceCapabilityInfo(
    val totalRamMb: Long,
    val availableRamMb: Long,
    val isLowMemory: Boolean,
    val memoryClassMb: Int,
    val largeMemoryClassMb: Int,
    val cpuCores: Int,
    val maxWebGlTextureSize: Int,
    val gpuRenderer: String,
    val tier: CapabilityTier
)

object DeviceCapability {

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
        val memClass = am.memoryClass
        val largeMemClass = am.largeMemoryClass
        val cores = Runtime.getRuntime().availableProcessors()

        val tier = classifyCapability(
            totalRamMb = totalMb,
            availableRamMb = availMb,
            isLowMemory = memInfo.lowMemory,
            memoryClassMb = memClass,
            cpuCores = cores,
            maxTextureSize = maxWebGlTextureSize
        )

        return DeviceCapabilityInfo(
            totalRamMb = totalMb,
            availableRamMb = availMb,
            isLowMemory = memInfo.lowMemory,
            memoryClassMb = memClass,
            largeMemoryClassMb = largeMemClass,
            cpuCores = cores,
            maxWebGlTextureSize = maxWebGlTextureSize,
            gpuRenderer = gpuRenderer,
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
