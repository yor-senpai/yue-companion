package com.uacompanion.riko

import android.animation.TimeAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Volumetric Purple Yue Orb Canvas Renderer inspired directly by Yue 2.0 HTML Three.js orb.
 * Supports adaptive orb performance profiles (low / balanced / high), reduced motion,
 * touch-drag spring physics, orbital micro-particles, and all 10 VoiceSessionState values.
 */
class JarvisOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private data class OrbitalParticle(
        var angle: Float,
        var radiusMul: Float,
        var speed: Float,
        var size: Float,
        var alpha: Int
    )

    private var sessionState: VoiceSessionState = VoiceSessionState.IDLE
    private var themePreset: YueThemePreset = YueThemePreset.MIDNIGHT
    private var orbProfile: String = "balanced"
    private var reducedMotion: Boolean = false

    private var targetAmplitude: Float = 0f
    private var smoothAmplitude: Float = 0f

    private var pulsePhase = 0f
    private var swirlPhase = 0f
    private var curSpeed = 0.48f
    private var curBright = 1.0f
    private var curSwirl = 0.35f
    private var curPulse = 0.04f

    // Spring-damped touch/drag physics
    private var dragOffsetX = 0f
    private var dragOffsetY = 0f
    private var targetOffsetX = 0f
    private var targetOffsetY = 0f
    private var touchAmp = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var isDragging = false

    private var frameCount = 0
    private var fpsWindowStartNs = 0L
    private var lastDrawMs = 0L
    private var fpsSampleSum = 0L
    private var fpsSampleCount = 0

    @Volatile
    var currentFps: Int = 60
        private set

    @Volatile
    var avgFps: Int = 60
        private set

    @Volatile
    var frameDrops: Int = 0
        private set

    private var isPaused = false
    private val animator = TimeAnimator()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val spherePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val swirlPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val innerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val specPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val specPillRect = RectF()

    private val particles = mutableListOf<OrbitalParticle>()
    private var cachedW = 0
    private var cachedH = 0
    private var cachedTheme: YueThemePreset? = null

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
        rebuildParticles()
        animator.setTimeListener { _, _, deltaMs ->
            if (isPaused) return@setTimeListener
            val nowMs = System.currentTimeMillis()
            val minFrameMs = when (orbProfile) {
                "low" -> 33L
                "high" -> 15L
                else -> 22L
            }
            if (nowMs - lastDrawMs < minFrameMs) return@setTimeListener
            lastDrawMs = nowMs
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

    fun setThemePreset(preset: YueThemePreset) {
        if (themePreset != preset) {
            themePreset = preset
            cachedTheme = null
            invalidate()
        }
    }

    fun setOrbProfile(profile: String) {
        val norm = profile.lowercase()
        if (orbProfile != norm) {
            orbProfile = norm
            rebuildParticles()
            invalidate()
        }
    }

    fun setReducedMotion(flag: Boolean) {
        reducedMotion = flag
        invalidate()
    }

    fun setSessionState(state: VoiceSessionState) {
        sessionState = state
    }

    fun setVoiceLevel(level: Float) {
        targetAmplitude = level.coerceIn(0f, 1f)
    }

    private fun rebuildParticles() {
        particles.clear()
        val count = when (orbProfile) {
            "low" -> 0
            "high" -> 48
            else -> 24
        }
        for (i in 0 until count) {
            val angle = (i * 2.39996f) % (Math.PI.toFloat() * 2f)
            val radiusMul = 1.08f + ((i % 7) * 0.055f)
            val speed = 0.25f + ((i % 5) * 0.12f)
            val size = 2.2f + (i % 3) * 1.1f
            val alpha = 85 + (i % 4) * 30
            particles.add(OrbitalParticle(angle, radiusMul, speed, size, alpha))
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val maxPull = minOf(width, height) * 0.055f
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isDragging = true
                lastTouchX = event.x
                lastTouchY = event.y
                touchAmp = 1f
                targetOffsetX = ((event.x - width * 0.5f) / (width * 0.5f)).coerceIn(-1f, 1f) * maxPull
                targetOffsetY = ((event.y - height * 0.45f) / (height * 0.5f)).coerceIn(-1f, 1f) * maxPull
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!isDragging) return false
                val dx = event.x - lastTouchX
                val dy = event.y - lastTouchY
                lastTouchX = event.x
                lastTouchY = event.y
                swirlPhase += (dx - dy) * 0.004f
                touchAmp = minOf(1.2f, touchAmp + 0.12f)
                targetOffsetX = ((event.x - width * 0.5f) / (width * 0.5f)).coerceIn(-1f, 1f) * maxPull
                targetOffsetY = ((event.y - height * 0.45f) / (height * 0.5f)).coerceIn(-1f, 1f) * maxPull
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                targetOffsetX = 0f
                targetOffsetY = 0f
                parent?.requestDisallowInterceptTouchEvent(false)
                performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        return super.performClick()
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
        val cy = h * 0.44f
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
        smoothAmplitude += (targetAmplitude - smoothAmplitude) * (dt * 12f).coerceAtMost(1f)
        val (tSpeed, tBright, tSwirl, tPulse) = when (sessionState) {
            VoiceSessionState.IDLE, VoiceSessionState.STOPPING -> Quad(0.48f, 1.00f, 0.35f, 0.035f)
            VoiceSessionState.WAKE_WORD_DETECTED -> Quad(1.45f, 1.32f, 1.05f, 0.16f)
            VoiceSessionState.CONNECTED -> Quad(0.65f, 1.12f, 0.45f, 0.05f)
            VoiceSessionState.CONNECTING, VoiceSessionState.RECONNECTING -> Quad(1.30f, 1.15f, 1.10f, 0.08f)
            VoiceSessionState.LISTENING -> Quad(0.95f, 1.24f, 0.65f, 0.11f)
            VoiceSessionState.USER_SPEAKING -> Quad(1.20f, 1.34f, 0.85f, 0.17f)
            VoiceSessionState.PROCESSING -> Quad(1.60f, 1.20f, 1.48f, 0.09f)
            VoiceSessionState.YUE_SPEAKING -> Quad(1.35f, 1.38f, 0.92f, 0.22f)
            VoiceSessionState.ERROR -> Quad(0.24f, 0.68f, 0.15f, 0.02f)
        }
        val k = (dt * 4.5f).coerceAtMost(1f)
        curSpeed += (tSpeed - curSpeed) * k
        curBright += (tBright - curBright) * k
        curSwirl += (tSwirl - curSwirl) * k
        curPulse += (tPulse - curPulse) * k

        val mScale = if (reducedMotion) 0.18f else 1.0f
        pulsePhase += dt * (curSpeed * 2.2f + smoothAmplitude * 2.8f) * mScale
        swirlPhase += dt * (0.45f + curSwirl * 0.9f) * mScale

        dragOffsetX += (targetOffsetX - dragOffsetX) * (dt * 8.5f).coerceAtMost(1f)
        dragOffsetY += (targetOffsetY - dragOffsetY) * (dt * 8.5f).coerceAtMost(1f)
        touchAmp = maxOf(0f, touchAmp - dt * 2.2f)

        if (!reducedMotion && particles.isNotEmpty()) {
            for (p in particles) {
                p.angle += dt * p.speed * (0.6f + curSwirl)
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (cachedW != width || cachedH != height || cachedTheme != themePreset) {
            rebuildBackgroundShaders(width, height)
        }

        frameCount++
        val nowNs = System.nanoTime()
        if (fpsWindowStartNs == 0L) fpsWindowStartNs = nowNs
        val elapsedNs = nowNs - fpsWindowStartNs
        if (elapsedNs >= 1_000_000_000L) {
            val fps = ((frameCount * 1_000_000_000L) / elapsedNs).toInt().coerceIn(1, 120)
            currentFps = fps
            fpsSampleSum += fps
            fpsSampleCount++
            avgFps = (fpsSampleSum / fpsSampleCount).toInt().coerceIn(1, 120)
            val targetFloor = when (orbProfile) {
                "low" -> 22
                "high" -> 42
                else -> 30
            }
            if (fps < targetFloor) frameDrops++
            frameCount = 0
            fpsWindowStartNs = nowNs
        }

        // 1. Atmospheric Yue purple radial backdrop
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val mScale = if (reducedMotion) 0.18f else 1.0f
        val floatY = if (sessionState == VoiceSessionState.YUE_SPEAKING) {
            sin(pulsePhase * 1.8f) * (7f + smoothAmplitude * 12f) * mScale
        } else {
            sin(pulsePhase * 0.9f) * 5f * mScale
        }

        val cx = w * 0.5f + dragOffsetX
        val cy = h * 0.44f + dragOffsetY + floatY
        val baseRadius = minOf(w, h) * 0.255f
        val radius = baseRadius * (1f + sin(pulsePhase) * curPulse * mScale + smoothAmplitude * 0.095f * mScale + touchAmp * 0.03f)

        val primaryLight = when (sessionState) {
            VoiceSessionState.ERROR -> Color.parseColor("#FB7185")
            VoiceSessionState.RECONNECTING -> Color.parseColor("#FBBF24")
            else -> themePreset.orbCoreLight
        }
        val primaryMid = when (sessionState) {
            VoiceSessionState.ERROR -> Color.parseColor("#F43F5E")
            VoiceSessionState.RECONNECTING -> Color.parseColor("#D97706")
            else -> themePreset.orbCoreMid
        }
        val primaryDeep = when (sessionState) {
            VoiceSessionState.ERROR -> Color.parseColor("#4C0519")
            VoiceSessionState.RECONNECTING -> Color.parseColor("#451A03")
            else -> themePreset.orbCoreDeep
        }
        val electric = when (sessionState) {
            VoiceSessionState.ERROR -> Color.parseColor("#F43F5E")
            VoiceSessionState.RECONNECTING -> Color.parseColor("#F59E0B")
            else -> themePreset.accentColor
        }

        // 2. Soft atmospheric additive halo
        val haloRadius = radius * (1.62f + smoothAmplitude * 0.28f)
        auraPaint.shader = RadialGradient(
            cx,
            cy,
            haloRadius,
            intArrayOf(
                withAlpha(primaryLight, ((if (sessionState == VoiceSessionState.YUE_SPEAKING) 95 else 62) * curBright).toInt().coerceIn(20, 145)),
                withAlpha(electric, 32),
                Color.TRANSPARENT
            ),
            floatArrayOf(0.36f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, haloRadius, auraPaint)

        // 3. Orbital micro-particles (disabled on LOW or Reduced Motion)
        if (!reducedMotion && particles.isNotEmpty()) {
            for (p in particles) {
                val pr = radius * (p.radiusMul + smoothAmplitude * 0.12f)
                val px = cx + cos(p.angle) * pr
                val py = cy + sin(p.angle * 0.85f) * pr * 0.92f
                particlePaint.color = withAlpha(primaryLight, (p.alpha * curBright).toInt().coerceIn(20, 190))
                canvas.drawCircle(px, py, p.size, particlePaint)
            }
        }

        // 4. Concentric pulse wave ring during active voice states
        if (sessionState == VoiceSessionState.LISTENING ||
            sessionState == VoiceSessionState.USER_SPEAKING ||
            sessionState == VoiceSessionState.YUE_SPEAKING ||
            sessionState == VoiceSessionState.CONNECTING
        ) {
            val ringExpand = (sin(pulsePhase) * 0.5f + 0.5f)
            ringPaint.color = withAlpha(primaryLight, ((1f - ringExpand) * 76).toInt().coerceIn(14, 90))
            ringPaint.strokeWidth = 2.6f
            canvas.drawCircle(cx, cy, radius * (1.10f + ringExpand * 0.28f), ringPaint)
        }

        // 5. Core Volumetric Purple Sphere
        val lightDx = if (sessionState == VoiceSessionState.PROCESSING) cos(swirlPhase) * 0.26f else -0.26f
        val lightDy = if (sessionState == VoiceSessionState.PROCESSING) sin(swirlPhase) * 0.26f else -0.30f
        spherePaint.shader = RadialGradient(
            cx + radius * lightDx,
            cy + radius * lightDy,
            radius * 1.48f,
            intArrayOf(
                Color.parseColor("#F5F0FF"),
                primaryLight,
                primaryMid,
                themePreset.accentBlueViolet,
                primaryDeep
            ),
            floatArrayOf(0.0f, 0.16f, 0.48f, 0.74f, 1.0f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius, spherePaint)

        // 6. Internal flowing filament swirl
        canvas.save()
        canvas.rotate(Math.toDegrees(swirlPhase.toDouble()).toFloat(), cx, cy)
        swirlPaint.shader = SweepGradient(
            cx,
            cy,
            intArrayOf(
                withAlpha(electric, 0),
                withAlpha(primaryLight, 70),
                withAlpha(themePreset.accentBlueViolet, 45),
                withAlpha(electric, 0)
            ),
            floatArrayOf(0f, 0.35f, 0.7f, 1f)
        )
        canvas.drawCircle(cx, cy, radius * 0.94f, swirlPaint)
        canvas.restore()

        // 7. Inner glass curvature + Fresnel rim
        innerGlowPaint.shader = LinearGradient(
            cx - radius,
            cy - radius,
            cx + radius,
            cy + radius,
            Color.argb(42, 245, 240, 255),
            Color.argb(128, 8, 6, 17),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, radius, innerGlowPaint)

        rimPaint.color = withAlpha(primaryLight, (150 * curBright).toInt().coerceIn(60, 220))
        rimPaint.strokeWidth = 2.8f
        canvas.drawCircle(cx, cy, radius - 1.4f, rimPaint)

        // 8. Dual specular highlights
        canvas.save()
        canvas.rotate(-34f, cx - radius * 0.42f, cy - radius * 0.45f)
        specPaint.shader = null
        specPaint.color = Color.argb(230, 245, 240, 255)
        val pillW = radius * 0.22f
        val pillH = radius * 0.085f
        val hx = cx - radius * 0.43f
        val hy = cy - radius * 0.45f
        specPillRect.set(hx - pillW * 0.5f, hy - pillH * 0.5f, hx + pillW * 0.5f, hy + pillH * 0.5f)
        canvas.drawRoundRect(specPillRect, pillH, pillH, specPaint)
        canvas.restore()

        specPaint.color = Color.argb(52, 196, 165, 255)
        canvas.drawCircle(cx + radius * 0.28f, cy + radius * 0.26f, radius * 0.16f, specPaint)
    }

    private data class Quad(val speed: Float, val bright: Float, val swirl: Float, val pulse: Float)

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
