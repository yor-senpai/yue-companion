package com.uacompanion.riko

import android.animation.TimeAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.math.sin

/**
 * Dual-strand translucent audio waveform flanking the bottom mic area (Rox style).
 */
class RoxWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var accentColor = RoxThemePreset.EMERALD.accentColor
    private var targetLevel = 0f
    private var smoothLevel = 0.05f
    private var phase = 0f
    private var active = false
    private var paused = false

    private val animator = TimeAnimator()
    private val wavePaintPrimary = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 3.2f
    }
    private val wavePaintSecondary = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = 2.0f
    }
    private val path1 = Path()
    private val path2 = Path()

    init {
        animator.setTimeListener { _, _, deltaMs ->
            if (paused) return@setTimeListener
            val dt = deltaMs.coerceIn(1L, 50L) / 1000f
            val baseTarget = if (active) maxOf(0.18f, targetLevel) else 0.05f
            smoothLevel += (baseTarget - smoothLevel) * (dt * 10f).coerceAtMost(1f)
            phase += dt * (if (active) 5.5f + smoothLevel * 4.5f else 1.8f)
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!paused && !animator.isStarted) animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    fun setThemePreset(preset: RoxThemePreset) {
        accentColor = preset.accentColor
        invalidate()
    }

    fun setVoiceState(level: Float, isActive: Boolean) {
        targetLevel = level.coerceIn(0f, 1f)
        active = isActive
    }

    fun setPaused(isPaused: Boolean) {
        paused = isPaused
        if (isPaused) {
            if (animator.isRunning) animator.pause()
        } else {
            if (animator.isPaused) animator.resume()
            else if (!animator.isStarted && isAttachedToWindow) animator.start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val midY = h * 0.5f
        val maxAmp = h * 0.36f * smoothLevel
        val alphaMain = if (active) 190 else 80
        val alphaSub = if (active) 115 else 45

        wavePaintPrimary.color = Color.argb(
            alphaMain,
            Color.red(accentColor),
            Color.green(accentColor),
            Color.blue(accentColor)
        )
        wavePaintSecondary.color = Color.argb(
            alphaSub,
            255,
            255,
            255
        )

        buildSineWave(path1, w, midY, maxAmp, freq = 3.2f, phaseShift = phase)
        buildSineWave(path2, w, midY, maxAmp * 0.65f, freq = 4.6f, phaseShift = -phase * 1.25f)

        canvas.drawPath(path2, wavePaintSecondary)
        canvas.drawPath(path1, wavePaintPrimary)
    }

    private fun buildSineWave(
        path: Path,
        w: Float,
        midY: Float,
        amp: Float,
        freq: Float,
        phaseShift: Float
    ) {
        path.reset()
        val steps = 48
        val gapHalf = w * 0.17f
        val cx = w * 0.5f
        for (i in 0..steps) {
            val t = i / steps.toFloat()
            val x = t * w
            val edgeEnvelope = sin(Math.PI * t).toFloat()
            val centerDip = if (kotlin.math.abs(x - cx) < gapHalf) 0.12f else 1.0f
            val y = midY + sin((t * Math.PI * 2.0 * freq + phaseShift).toDouble()).toFloat() *
                amp * edgeEnvelope * centerDip
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
    }
}
