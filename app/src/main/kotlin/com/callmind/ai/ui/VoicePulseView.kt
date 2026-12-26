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
import kotlin.math.min
import kotlin.math.sin

/**
 * Minimal flat 5-bar voice level indicator using the app's single accent color
 * (@color/accent — #7E22CE light / #D8B4FE dark). Zero gradients or glowing halos.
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

    var energy: Float = 0.55f
        set(value) {
            field = value.coerceIn(0.18f, 1.35f)
        }

    private var phase = 0f
    private var ringPhase = 0f
    private var animator: ValueAnimator? = null

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.accent)
        style = Paint.Style.FILL
    }
    private val barRect = RectF()
    private val barMultipliers = floatArrayOf(0.45f, 0.78f, 1.0f, 0.78f, 0.45f)
    private val barPhaseOffsets = floatArrayOf(0.0f, 0.9f, 1.8f, 2.7f, 3.6f)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val minDim = min(w, h)
        barPaint.color = context.getColor(R.color.accent)
        val totalW = if (compact) (w * 0.45f).coerceAtMost(minDim * 2.2f) else minDim * 0.9f
        val maxH = if (compact) h * 0.78f else minDim * 0.65f
        drawBars(canvas, cx, cy, totalW, maxH, energy)
    }

    private fun drawBars(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        totalWidth: Float,
        maxBarHeight: Float,
        amp: Float,
    ) {
        val count = barMultipliers.size
        val slotW = totalWidth / count
        val barW = slotW * 0.48f
        val corner = barW / 2f
        val startX = cx - totalWidth / 2f + (slotW - barW) / 2f
        val minH = (maxBarHeight * 0.18f).coerceAtLeast(barW)

        for (i in 0 until count) {
            val wave = 0.5f + 0.5f * sin(phase * 2.1f + barPhaseOffsets[i]).toFloat()
            val h = (minH + (maxBarHeight - minH) * wave * barMultipliers[i] * amp)
                .coerceIn(minH, maxBarHeight)
            val left = startX + i * slotW
            val top = cy - h / 2f
            barRect.set(left, top, left + barW, top + h)
            canvas.drawRoundRect(barRect, corner, corner, barPaint)
        }
    }

    fun startAnimation() {
        if (animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                val frac = va.animatedValue as Float
                ringPhase = frac
                phase = (frac * 2.0 * PI).toFloat()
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
