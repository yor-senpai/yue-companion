package com.uacompanion.riko

import android.animation.TimeAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 60+ FPS pure Canvas holographic Jarvis Particle Orb & Connected Nodes core.
 * Reacts smoothly to voice amplitude, connection state, and executed phone agent actions
 * without any WebView or 3D engine overhead.
 */
class JarvisOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    enum class OrbState {
        IDLE,
        CONNECTING,
        LISTENING,
        SPEAKING,
        EXECUTING
    }

    private data class FibParticle(
        val x: Float,
        val y: Float,
        val z: Float,
        val seed: Float,
        val isPrimaryPink: Boolean
    )

    private data class OrbitNode(
        val key: String,
        val label: String,
        val baseAngleDeg: Float
    )

    private val particles: List<FibParticle> = buildSphereParticles(170)
    private val orbitNodes = listOf(
        OrbitNode("APPS", "Apps", -60f),
        OrbitNode("WEB", "Web", 0f),
        OrbitNode("NOTES", "Notes", 60f),
        OrbitNode("CLOCK", "Clock", 120f),
        OrbitNode("COMM", "Comm", 180f),
        OrbitNode("BRAIN", "Brain", 240f)
    )

    private var state: OrbState = OrbState.IDLE
    private var targetAmplitude: Float = 0f
    private var smoothAmplitude: Float = 0f
    private var activeNodeKey: String = ""
    private var activeNodeUntilMs: Long = 0L

    private var rotationAngle = 0f
    private var ringAngle = 0f
    private var pulsePhase = 0f

    // FPS tracking for diagnostic dashboard
    private var frameCount = 0
    private var fpsWindowStartNs = 0L
    @Volatile
    var currentFps: Int = 60
        private set

    private var isPaused = false
    private val animator = TimeAnimator()

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val dashedRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(12f, 16f), 0f)
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val nodeFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val nodeLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
    }

    private var lastWidth = 0
    private var lastHeight = 0
    private var outerAuraShader: RadialGradient? = null

    private val colorPink = Color.parseColor("#EC4899")
    private val colorPurple = Color.parseColor("#A855F7")
    private val colorRose = Color.parseColor("#F9A8D4")
    private val colorCyan = Color.parseColor("#22D3EE")
    private val colorGreen = Color.parseColor("#10B981")

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
        animator.setTimeListener { _, _, deltaMs ->
            if (isPaused) return@setTimeListener
            val dt = (deltaMs.coerceIn(1L, 50L)) / 1000f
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

    fun setOrbState(newState: OrbState) {
        state = newState
    }

    fun setVoiceLevel(level: Float) {
        targetAmplitude = level.coerceIn(0f, 1f)
    }

    fun pulseNode(nodeKey: String, durationMs: Long = 2600L) {
        activeNodeKey = nodeKey.uppercase()
        activeNodeUntilMs = android.os.SystemClock.uptimeMillis() + durationMs
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != lastWidth || h != lastHeight) {
            lastWidth = w
            lastHeight = h
            val cx = w * 0.5f
            val cy = h * 0.45f
            val radius = (minOf(w, h) * 0.46f).coerceAtLeast(120f)
            outerAuraShader = RadialGradient(
                cx,
                cy,
                radius,
                intArrayOf(
                    Color.argb(95, 236, 72, 153),
                    Color.argb(46, 168, 85, 247),
                    Color.argb(0, 7, 6, 12)
                ),
                floatArrayOf(0f, 0.46f, 1f),
                Shader.TileMode.CLAMP
            )
            glowPaint.shader = outerAuraShader
        }
    }

    private fun updateSimulation(dt: Float) {
        smoothAmplitude += (targetAmplitude - smoothAmplitude) * (dt * 12f).coerceAtMost(1f)
        val spinSpeed = when (state) {
            OrbState.IDLE -> 0.36f
            OrbState.CONNECTING -> 1.45f
            OrbState.LISTENING -> 0.72f
            OrbState.SPEAKING -> 1.05f + smoothAmplitude * 0.9f
            OrbState.EXECUTING -> 1.65f
        }
        rotationAngle += spinSpeed * dt
        ringAngle += spinSpeed * 28f * dt
        pulsePhase += dt * (2.1f + smoothAmplitude * 4.5f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Update FPS telemetry
        frameCount++
        val nowNs = System.nanoTime()
        if (fpsWindowStartNs == 0L) fpsWindowStartNs = nowNs
        val elapsedNs = nowNs - fpsWindowStartNs
        if (elapsedNs >= 1_000_000_000L) {
            currentFps = ((frameCount * 1_000_000_000L) / elapsedNs).toInt().coerceIn(1, 120)
            frameCount = 0
            fpsWindowStartNs = nowNs
        }

        val cx = w * 0.5f
        val cy = h * 0.45f
        val minDim = minOf(w, h)
        val baseOrbRadius = minDim * 0.21f
        val orbitRadius = minDim * 0.36f

        val breath = 0.03f * sin(pulsePhase)
        val energyBoost = when (state) {
            OrbState.SPEAKING -> 0.09f + smoothAmplitude * 0.22f
            OrbState.LISTENING -> 0.05f + smoothAmplitude * 0.12f
            OrbState.CONNECTING, OrbState.EXECUTING -> 0.08f
            OrbState.IDLE -> 0f
        }
        val activeRadius = baseOrbRadius * (1f + breath + energyBoost)

        // 1. Ambient Cosmic Glow
        canvas.drawCircle(cx, cy, minDim * 0.46f, glowPaint)

        // 2. Orbiting Satellite Agent Nodes (inspired by Jarvis connected apps hub)
        val nowUptime = android.os.SystemClock.uptimeMillis()
        val highlightedKey = if (nowUptime < activeNodeUntilMs) activeNodeKey else ""

        dashedRingPaint.color = Color.argb(55, 236, 72, 153)
        dashedRingPaint.strokeWidth = 2f
        canvas.save()
        canvas.rotate(ringAngle * 0.25f, cx, cy)
        canvas.drawCircle(cx, cy, orbitRadius, dashedRingPaint)
        canvas.restore()

        val nodeRadius = (minDim * 0.022f).coerceIn(10f, 18f)
        nodeLabelPaint.textSize = (minDim * 0.028f).coerceIn(22f, 30f)

        for (node in orbitNodes) {
            val rad = Math.toRadians((node.baseAngleDeg + ringAngle * 0.14f).toDouble())
            val nx = cx + (orbitRadius * cos(rad)).toFloat()
            val ny = cy + (orbitRadius * sin(rad)).toFloat()
            val isNodeHot = node.key == highlightedKey ||
                (state == OrbState.EXECUTING && node.key == "APPS")

            linePaint.color = if (isNodeHot) Color.argb(190, 236, 72, 153) else Color.argb(40, 168, 85, 247)
            linePaint.strokeWidth = if (isNodeHot) 3.5f else 1.5f
            canvas.drawLine(cx, cy, nx, ny, linePaint)

            nodeFillPaint.color = if (isNodeHot) colorPink else Color.argb(215, 28, 21, 46)
            canvas.drawCircle(nx, ny, if (isNodeHot) nodeRadius * 1.25f else nodeRadius, nodeFillPaint)

            ringPaint.color = if (isNodeHot) colorRose else Color.argb(110, 168, 85, 247)
            ringPaint.strokeWidth = if (isNodeHot) 2.5f else 1.6f
            canvas.drawCircle(nx, ny, if (isNodeHot) nodeRadius * 1.25f else nodeRadius, ringPaint)

            nodeLabelPaint.color = if (isNodeHot) colorRose else Color.argb(175, 216, 208, 242)
            canvas.drawText(node.label, nx, ny + nodeRadius + 24f, nodeLabelPaint)
        }

        // 3. Outer Gyroscope Arcs
        val accentColor = when (state) {
            OrbState.LISTENING -> colorGreen
            OrbState.EXECUTING -> colorCyan
            OrbState.CONNECTING -> colorPurple
            OrbState.SPEAKING, OrbState.IDLE -> colorPink
        }

        ringPaint.color = Color.argb(95, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor))
        ringPaint.strokeWidth = 3f
        canvas.drawCircle(cx, cy, activeRadius * 1.18f, ringPaint)

        val sweepR = activeRadius * (1.28f + 0.08f * sin(pulsePhase * 1.7f))
        ringPaint.color = Color.argb(55, 168, 85, 247)
        ringPaint.strokeWidth = 2f
        canvas.drawCircle(cx, cy, sweepR, ringPaint)

        // 4. Holographic 3D Particle Sphere
        val cosY = cos(rotationAngle)
        val sinY = sin(rotationAngle)
        val tiltX = 0.35f + 0.12f * sin(rotationAngle * 0.4f)
        val cosX = cos(tiltX)
        val sinX = sin(tiltX)
        val dotBase = (minDim * 0.0052f).coerceIn(2.4f, 4.8f)

        for (p in particles) {
            // Rotate around Y then tilt slightly around X
            val rx = p.x * cosY - p.z * sinY
            val rz0 = p.x * sinY + p.z * cosY
            val ry = p.y * cosX - rz0 * sinX
            val rz = p.y * sinX + rz0 * cosX

            // Audio-reactive surface wave ripple
            val wave = 1f + (smoothAmplitude * 0.24f + 0.03f) * sin(pulsePhase * 2f + p.seed * 6.28f)
            val perspective = 1f / (2.6f - rz * 0.75f)
            val px = cx + rx * activeRadius * wave * perspective * 2.15f
            val py = cy + ry * activeRadius * wave * perspective * 2.15f

            val depthAlpha = ((rz + 1f) * 0.5f).coerceIn(0.18f, 1f)
            val baseColor = when {
                state == OrbState.LISTENING && p.seed > 0.72f -> colorGreen
                state == OrbState.EXECUTING && p.seed > 0.65f -> colorCyan
                p.isPrimaryPink -> colorPink
                else -> colorPurple
            }

            particlePaint.color = Color.argb(
                (depthAlpha * 235).toInt().coerceIn(35, 255),
                Color.red(baseColor),
                Color.green(baseColor),
                Color.blue(baseColor)
            )
            val r = dotBase * (0.65f + depthAlpha * 0.85f + smoothAmplitude * 0.4f)
            canvas.drawCircle(px, py, r, particlePaint)
        }

        // 5. Inner Neural Core Spark
        nodeFillPaint.color = Color.argb((120 + (smoothAmplitude * 120).toInt()).coerceIn(90, 240), 249, 168, 212)
        canvas.drawCircle(cx, cy, activeRadius * (0.14f + smoothAmplitude * 0.12f), nodeFillPaint)
    }

    private fun buildSphereParticles(count: Int): List<FibParticle> {
        val list = ArrayList<FibParticle>(count)
        val goldenAngle = (PI * (3.0 - sqrt(5.0))).toFloat()
        for (i in 0 until count) {
            val y = 1f - (i.toFloat() / (count - 1).toFloat()) * 2f
            val r = sqrt((1f - y * y).coerceAtLeast(0f))
            val theta = goldenAngle * i
            val x = cos(theta) * r
            val z = sin(theta) * r
            list.add(
                FibParticle(
                    x = x,
                    y = y,
                    z = z,
                    seed = (i.toFloat() / count.toFloat()),
                    isPrimaryPink = (i % 3 != 0)
                )
            )
        }
        return list
    }
}
