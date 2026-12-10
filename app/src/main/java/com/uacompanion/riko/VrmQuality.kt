package com.uacompanion.riko

enum class VrmQuality(
    val title: String,
    val displayLabel: String,
    val resolutionScale: Float,
    val maxFps: Int,
    val shadowLabel: String,
    val textureLabel: String,
    val summary: String
) {
    AUTOMATIC(
        title = "AUTO",
        displayLabel = "Auto",
        resolutionScale = 0.80f,
        maxFps = 60,
        shadowLabel = "Adaptive",
        textureLabel = "Adaptive (512–2048px)",
        summary = "Adapts resolution, lighting, outlines & spring-bones dynamically from live FPS, RAM & thermals. Default."
    ),
    HIGH(
        title = "HIGH",
        displayLabel = "High",
        resolutionScale = 0.95f,
        maxFps = 60,
        shadowLabel = "Core Mesh Shadows",
        textureLabel = "High (<=2048px)",
        summary = "Enhanced animation quality, 60 FPS target, 3-point lighting & MToon outlines. Auto-protects under overload."
    ),
    MEDIUM(
        title = "BALANCED",
        displayLabel = "Balanced",
        resolutionScale = 1.0f,
        maxFps = 45,
        shadowLabel = "Contact Shadow",
        textureLabel = "Balanced (<=1536px)",
        summary = "Normal expressions and animations, 45 FPS target & smooth lip-sync."
    ),
    LOW(
        title = "LOW",
        displayLabel = "Low",
        resolutionScale = 0.85f,
        maxFps = 30,
        shadowLabel = "Contact Shadow",
        textureLabel = "Low (<=1024px)",
        summary = "Lightweight avatar rendering, 30 FPS target, throttled spring-bones & low VRAM for entry Android devices."
    );

    companion object {
        fun fromName(name: String?): VrmQuality {
            return when (name?.trim()?.uppercase()) {
                "AUTO", "AUTOMATIC" -> AUTOMATIC
                "HIGH" -> HIGH
                "BALANCED", "MEDIUM" -> MEDIUM
                "LOW" -> LOW
                else -> AUTOMATIC
            }
        }
    }
}
