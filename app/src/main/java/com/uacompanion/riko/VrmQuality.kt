package com.uacompanion.riko

enum class VrmQuality(
    val title: String,
    val resolutionScale: Float,
    val maxFps: Int,
    val shadowLabel: String,
    val textureLabel: String,
    val summary: String
) {
    AUTOMATIC(
        title = "AUTOMATIC",
        resolutionScale = 0.80f,
        maxFps = 60,
        shadowLabel = "Adaptive",
        textureLabel = "Adaptive (512–2048px)",
        summary = "Adapts resolution, lighting, outlines & spring-bones dynamically from live FPS, RAM & thermals. Default."
    ),
    HIGH(
        title = "HIGH",
        resolutionScale = 0.95f,
        maxFps = 60,
        shadowLabel = "Core Mesh Shadows",
        textureLabel = "High (<=2048px)",
        summary = "Target 60 FPS, higher resolution, 3-point lighting & MToon outlines. Auto-protects under overload."
    ),
    MEDIUM(
        title = "MEDIUM",
        resolutionScale = 0.80f,
        maxFps = 45,
        shadowLabel = "Contact Shadow",
        textureLabel = "Medium (<=1024px)",
        summary = "Target 45 FPS, balanced resolution, full facial expressions & smooth lip-sync."
    ),
    LOW(
        title = "LOW",
        resolutionScale = 0.60f,
        maxFps = 30,
        shadowLabel = "Contact Shadow",
        textureLabel = "Low (<=512px)",
        summary = "Target 30 FPS, lightweight lighting, throttled spring-bones & lower VRAM for 2GB RAM phones."
    );

    companion object {
        fun fromName(name: String?): VrmQuality {
            return entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: AUTOMATIC
        }
    }
}
