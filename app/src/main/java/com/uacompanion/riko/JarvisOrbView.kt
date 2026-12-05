package com.uacompanion.riko

import android.animation.TimeAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.sin

/**
 * 60+ FPS Canvas renderer producing the Rox-inspired luminous 3D glass sphere orb
 * with ambient emerald/accent atmospheric backdrop and smooth transitions across
 * all VoiceSessionState values.
 */
class JarvisOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class OrbState {
        IDLE,
        CONNECTING,
        CONNECTED,
        LISTENING,
        PROCESSING,
        SPEAKING,
        RECONNECTING,
        ERROR
    }

    private var state: OrbState = OrbState.IDLE
    private var themePreset: RoxThemePreset = RoxThemePreset.EMERALD
    private var targetAmplitude: Float = 0f
    private var smoothAmplitude: Float = 0f

    private var pulsePhase = 0f
    private var shimmerAngle = 0f

    private var frameCount = 0
    private var fpsWindowStartNs = 0L
    @Volatile
    var currentFps: Int = 60
        private set

    private var isPaused = false
    private val animator = TimeAnimator()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val spherePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val innerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val specPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val specPillRect = RectF()

    private var cachedW = 0
    private var cachedH = 0
    private var cachedTheme: RoxThemePreset? = null

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
        animator.setTimeListener { _, _, deltaMs ->
            if (isPaused) return@setTimeListener
            val dt = deltaMs.coerceIn(1L, 50L) / 1000f
            updateSimulation(dt)
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!isPaused && !animator.isStarted) {
            fpsWindowStartNs = System.nanoTime()
            frameCount = 0
            animator.start()
        }
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    fun setPaused(paused: Boolean) {
        isPaused = paused
        if (paused) {
            if (animator.isRunning) animator.pause()
        } else {
            if (animator.isPaused) animator.resume()
            else if (!animator.isStarted && isAttachedToWindow) animator.start()
        }
    }

    fun setThemePreset(preset: RoxThemePreset) {
        if (themePreset != preset) {
            themePreset = preset
            cachedTheme = null
            invalidate()
        }
    }

    fun setSessionState(sessionState: VoiceSessionState) {
        state = when (sessionState) {
            VoiceSessionState.IDLE -> OrbState.IDLE
            VoiceSessionState.CONNECTING -> OrbState.CONNECTING
            VoiceSessionState.CONNECTED -> OrbState.CONNECTED
            VoiceSessionState.LISTENING -> OrbState.LISTENING
            VoiceSessionState.PROCESSING -> OrbState.PROCESSING
            VoiceSessionState.SPEAKING -> OrbState.SPEAKING
            VoiceSessionState.RECONNECTING -> OrbState.RECONNECTING
            VoiceSessionState.ERROR -> OrbState.ERROR
        }
    }

    fun setVoiceLevel(level: Float) {
        targetAmplitude = level.coerceIn(0f, 1f)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildBackgroundShaders(w, h)
    }

    private fun rebuildBackgroundShaders(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        cachedW = w
        cachedH = h
        cachedTheme = themePreset

        val cx = w * 0.5f
        val cy = h * 0.45f
        val dark = themePreset.bgTopColor
        val mist = themePreset.bgGlowColor

        bgPaint.shader = RadialGradient(
            cx,
            cy,
            maxOf(w, h) * 0.78f,
            intArrayOf(mist, interpolateColor(mist, dark, 0.72f), dark),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    private fun updateSimulation(dt: Float) {
        smoothAmplitude += (targetAmplitude - smoothAmplitude) * (dt * 11f).coerceAtMost(1f)
        val speed = when (state) {
            OrbState.IDLE -> 1.3f
            OrbState.CONNECTING, OrbState.RECONNECTING -> 2.8f
            OrbState.CONNECTED -> 1.6f
            OrbState.LISTENING -> 2.4f + smoothAmplitude * 2.2f
            OrbState.PROCESSING -> 3.6f
            OrbState.SPEAKING -> 3.0f + smoothAmplitude * 4.0f
            OrbState.ERROR -> 1.8f
        }
        pulsePhase += dt * speed
        shimmerAngle += dt * (speed * 0.5f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (cachedW != width || cachedH != height || cachedTheme != themePreset) {
            rebuildBackgroundShaders(width, height)
        }

        // FPS telemetry tracking
        frameCount++
        val nowNs = System.nanoTime()
        if (fpsWindowStartNs == 0L) fpsWindowStartNs = nowNs
        val elapsedNs = nowNs - fpsWindowStartNs
        if (elapsedNs >= 1_000_000_000L) {
            currentFps = ((frameCount * 1_000_000_000L) / elapsedNs).toInt().coerceIn(1, 120)
            frameCount = 0
            fpsWindowStartNs = nowNs
        }

        // 1. Atmospheric emerald/theme radial background
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val cx = w * 0.5f
        val cy = h * 0.45f
        val baseRadius = minOf(w, h) * 0.255f

        val breath = sin(pulsePhase) * 0.025f
        val stateBoost = when (state) {
            OrbState.IDLE -> 0f
            OrbState.CONNECTED -> 0.02f
            OrbState.LISTENING -> 0.035f + smoothAmplitude * 0.085f
            OrbState.SPEAKING -> 0.055f + smoothAmplitude * 0.135f
            OrbState.PROCESSING -> 0.045f + sin(pulsePhase * 2f) * 0.02f
            OrbState.CONNECTING, OrbState.RECONNECTING -> 0.03f
            OrbState.ERROR -> -0.01f
        }
        val radius = baseRadius * (1f + breath + stateBoost)

        val primaryLight = when (state) {
            OrbState.ERROR -> Color.parseColor("#FB7185")
            OrbState.RECONNECTING -> Color.parseColor("#FBBF24")
            else -> themePreset.orbCoreLight
        }
        val primaryMid = when (state) {
            OrbState.ERROR -> Color.parseColor("#E11D48")
            OrbState.RECONNECTING -> Color.parseColor("#D97706")
            else -> themePreset.orbCoreMid
        }
        val primaryDeep = when (state) {
            OrbState.ERROR -> Color.parseColor("#4C0519")
            OrbState.RECONNECTING -> Color.parseColor("#451A03")
            else -> themePreset.orbCoreDeep
        }

        // 2. Soft halo glow around sphere
        val haloRadius = radius * (1.58f + smoothAmplitude * 0.24f)
        auraPaint.shader = RadialGradient(
            cx,
            cy,
            haloRadius,
            intArrayOf(
                withAlpha(primaryLight, if (state == OrbState.SPEAKING) 90 else 58),
                withAlpha(primaryMid, 24),
                Color.TRANSPARENT
            ),
            floatArrayOf(0.38f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, haloRadius, auraPaint)

        // Concentric state rings during active Listening / Connecting / Speaking
        if (state == OrbState.LISTENING || state == OrbState.SPEAKING || state == OrbState.CONNECTING) {
            val ringExpand = (sin(pulsePhase) * 0.5f + 0.5f)
            ringPaint.color = withAlpha(primaryLight, ((1f - ringExpand) * 65).toInt().coerceIn(10, 80))
            ringPaint.strokeWidth = 2.5f
            canvas.drawCircle(cx, cy, radius * (1.12f + ringExpand * 0.25f), ringPaint)
        }

        // 3. Main 3D shaded glossy sphere
        val lightDx = if (state == OrbState.PROCESSING) cos(shimmerAngle) * 0.25f else -0.28f
        val lightDy = if (state == OrbState.PROCESSING) sin(shimmerAngle) * 0.25f else -0.30f
        spherePaint.shader = RadialGradient(
            cx + radius * lightDx,
            cy + radius * lightDy,
            radius * 1.48f,
            intArrayOf(
                Color.WHITE,
                primaryLight,
                primaryMid,
                primaryDeep
            ),
            floatArrayOf(0.0f, 0.14f, 0.58f, 1.0f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius, spherePaint)

        // Subtle inner shadow at bottom-right rim for deep 3D glass curvature
        innerGlowPaint.shader = LinearGradient(
            cx - radius,
            cy - radius,
            cx + radius,
            cy + radius,
            Color.argb(35, 255, 255, 255),
            Color.argb(120, 2, 10, 8),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius, innerGlowPaint)

        // Crisp translucent outer glass rim stroke
        rimPaint.color = withAlpha(primaryLight, 140)
        rimPaint.strokeWidth = 2.6f
        canvas.drawCircle(cx, cy, radius - 1.3f, rimPaint)

        // 4. Signature crisp top-left glass specular highlight pill
        canvas.save()
        canvas.rotate(-34f, cx - radius * 0.43f, cy - radius * 0.45f)
        specPaint.shader = null
        specPaint.color = Color.argb(225, 255, 255, 255)
        val pillW = radius * 0.22f
        val pillH = radius * 0.09f
        val hx = cx - radius * 0.44f
        val hy = cy - radius * 0.46f
        specPillRect.set(hx - pillW * 0.5f, hy - pillH * 0.5f, hx + pillW * 0.5f, hy + pillH * 0.5f)
        canvas.drawRoundRect(specPillRect, pillH, pillH, specPaint)
        canvas.restore()

        // Secondary soft sheen
        specPaint.color = Color.argb(46, 255, 255, 255)
        canvas.drawCircle(cx - radius * 0.30f, cy - radius * 0.30f, radius * 0.24f, specPaint)
    }

    companion object {
        private fun withAlpha(color: Int, alpha: Int): Int {
            return Color.argb(
                alpha.coerceIn(0, 255),
                Color.red(color),
                Color.green(color),
                Color.blue(color)
            )
        }

        private fun interpolateColor(c1: Int, c2: Int, t: Float): Int {
            val f = t.coerceIn(0f, 1f)
            val r = (Color.red(c1) + (Color.red(c2) - Color.red(c1)) * f).toInt()
            val g = (Color.green(c1) + (Color.green(c2) - Color.green(c1)) * f).toInt()
            val b = (Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * f).toInt()
            return Color.rgb(r, g, b)
        }
    }
}
