package com.uacompanion.riko

enum class VrmQuality(
    val title: String,
    val resolutionScale: Float,
    val maxFps: Int,
    val shadowLabel: String,
    val textureLabel: String,
    val summary: String
) {
    HIGH(
        title = "HIGH",
        resolutionScale = 1.0f,
        maxFps = 60,
        shadowLabel = "High (1024px)",
        textureLabel = "High (2048px)",
        summary = "Best visual quality. Requires a capable device."
    ),
    MEDIUM(
        title = "MEDIUM",
        resolutionScale = 0.8f,
        maxFps = 45,
        shadowLabel = "Medium (512px)",
        textureLabel = "Medium (1024px)",
        summary = "Balanced visual quality and performance. Default."
    ),
    LOW(
        title = "LOW",
        resolutionScale = 0.6f,
        maxFps = 30,
        shadowLabel = "Disabled",
        textureLabel = "Low (512px)",
        summary = "Optimized for devices with limited RAM."
    );

    companion object {
        fun fromName(name: String?): VrmQuality {
            return entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: MEDIUM
        }
    }
}
