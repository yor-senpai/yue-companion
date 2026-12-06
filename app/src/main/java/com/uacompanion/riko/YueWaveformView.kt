package com.uacompanion.riko

import android.animation.TimeAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.sin

/**
 * Yue 2.0 Purple Voice Cadence Waveform matching the symmetric centered bar equalizer
 * from the Yue 2.0 UI design.
 */
class YueWaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var themePreset: YueThemePreset = YueThemePreset.MIDNIGHT
    private var targetLevel = 0f
    private var smoothLevel = 0.04f
    private var phase = 0f
    private var active = false
    private var paused = false

    private val animator = TimeAnimator()
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barRect = RectF()
    private var cachedH = 0
    private var cachedTheme: YueThemePreset? = null

    init {
        animator.setTimeListener { _, _, deltaMs ->
            if (paused) return@setTimeListener
            val dt = deltaMs.coerceIn(1L, 50L) / 1000f
            val baseTarget = if (active) maxOf(0.22f, targetLevel) else 0.06f
            smoothLevel += (baseTarget - smoothLevel) * (dt * 11f).coerceAtMost(1f)
            phase += dt * (if (active) 7.5f + smoothLevel * 5.0f else 1.8f)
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

    fun setThemePreset(preset: YueThemePreset) {
        if (themePreset != preset) {
            themePreset = preset
            cachedTheme = null
            invalidate()
        }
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

        if (cachedH != height || cachedTheme != themePreset) {
            cachedH = height
            cachedTheme = themePreset
            barPaint.shader = LinearGradient(
                0f,
                0f,
                0f,
                h,
                themePreset.orbCoreLight,
                themePreset.orbCoreMid,
                Shader.TileMode.CLAMP
            )
        }

        val count = 28
        val barWidth = (w * 0.014f).coerceIn(4f, 8f)
        val gap = (w * 0.012f).coerceIn(3f, 7f)
        val totalWidth = count * barWidth + (count - 1) * gap
        val startX = (w - totalWidth) * 0.5f
        val midY = h * 0.5f

        barPaint.alpha = if (active) 235 else 110

        for (i in 0 until count) {
            val weight = 1f - abs(i - (count - 1) * 0.5f) / (count * 0.5f)
            val norm = if (active) {
                0.22f + 0.78f * weight * abs(sin(phase + i * 0.48f)) * (0.45f + smoothLevel * 0.85f)
            } else {
                0.14f + 0.16f * weight * abs(sin(phase * 0.45f + i * 0.35f))
            }
            val barH = (h * norm.coerceIn(0.12f, 0.92f)).coerceAtLeast(barWidth)
            val left = startX + i * (barWidth + gap)
            val top = midY - barH * 0.5f
            barRect.set(left, top, left + barWidth, top + barH)
            canvas.drawRoundRect(barRect, barWidth * 0.5f, barWidth * 0.5f, barPaint)
        }
    }
}
