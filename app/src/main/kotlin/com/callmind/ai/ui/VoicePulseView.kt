package com.callmind.ai.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import com.callmind.ai.R
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Restrained 9-bar flat waveform inspired by Nothing OS / Linear audio strips.
 * Renders subtle resting dots when idle and smooth symmetric bar heights when active.
 */
class VoicePulseView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    var compact: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var energy: Float = 0.25f
        set(value) {
            val clamped = value.coerceIn(0.15f, 1.3f)
            if (abs(clamped - field) > 0.005f) {
                field = clamped
                invalidate()
            }
        }

    private var phase = 0f
    private var smoothedEnergy = 0.25f
    private var animator: ValueAnimator? = null

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.accent)
        style = Paint.Style.FILL
    }
    private val barRect = RectF()
    private val barEnvelope = floatArrayOf(0.28f, 0.46f, 0.72f, 0.90f, 1.0f, 0.90f, 0.72f, 0.46f, 0.28f)
    private val barPhaseOffsets = floatArrayOf(0.0f, 0.65f, 1.25f, 1.85f, 2.45f, 3.05f, 3.65f, 4.25f, 4.85f)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val density = resources.displayMetrics.density
        val count = barEnvelope.size
        val barW = (if (compact) 2.5f else 3f) * density
        val gap = (if (compact) 3.5f else 5f) * density
        val maxTotalW = count * barW + (count - 1) * gap
        val totalW = maxTotalW.coerceAtMost(w * 0.92f)
        val step = (totalW - barW) / (count - 1).coerceAtLeast(1)
        val startX = (w - totalW) / 2f
        val cy = h / 2f
        val maxH = h * 0.86f
        val minH = barW
        val corner = barW / 2f

        val activeColor = context.getColor(R.color.accent)
        val idleColor = context.getColor(R.color.line)
        val isActive = smoothedEnergy > 0.22f
        barPaint.color = if (isActive) activeColor else idleColor

        for (i in 0 until count) {
            val wave = 0.5f + 0.5f * sin(phase * 2.2f + barPhaseOffsets[i]).toFloat()
            val normalizedAmp = ((smoothedEnergy - 0.15f) / 1.15f).coerceIn(0f, 1f)
            val barH = if (isActive) {
                (minH + (maxH - minH) * barEnvelope[i] * (0.22f + 0.78f * wave) * normalizedAmp)
                    .coerceIn(minH, maxH)
            } else {
                minH
            }
            val left = startX + i * step
            val top = cy - barH / 2f
            barRect.set(left, top, left + barW, top + barH)
            canvas.drawRoundRect(barRect, corner, corner, barPaint)
        }
    }

    fun startAnimation() {
        if (animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                val frac = va.animatedValue as Float
                phase = (frac * 2.0 * PI).toFloat()
                smoothedEnergy += (energy - smoothedEnergy) * 0.22f
                invalidate()
            }
            start()
        }
    }

    fun stopAnimation() {
        animator?.cancel()
        animator = null
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (visibility == VISIBLE && windowVisibility == VISIBLE) startAnimation()
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (isAttachedToWindow && visibility == VISIBLE && windowVisibility == VISIBLE) {
            startAnimation()
        } else {
            stopAnimation()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE && this.visibility == VISIBLE) {
            startAnimation()
        } else {
            stopAnimation()
        }
    }
}
