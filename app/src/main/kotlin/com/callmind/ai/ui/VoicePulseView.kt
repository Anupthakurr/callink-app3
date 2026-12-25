package com.callmind.ai.ui

import android.animation.ValueAnimator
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
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * Hardware-accelerated vector loading & voice-waveform animation matching CallMind AI's
 * Royal Indigo (#4F46E5) -> Electric Cyan (#06B6D4) palette. Zero external animation dependencies.
 *
 * - Hero mode (`compact = false`): soft ambient halo, dual expanding sonar rings, glowing orb,
 *   and 5 dancing harmonic waveform bars.
 * - Compact mode (`compact = true`): crisp 5-bar animated waveform driven by optional live RMS [energy].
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

    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val barRect = RectF()
    private val barMultipliers = floatArrayOf(0.45f, 0.78f, 1.0f, 0.78f, 0.45f)
    private val barPhaseOffsets = floatArrayOf(0.0f, 0.9f, 1.8f, 2.7f, 3.6f)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val cx = w / 2f
        val cy = h / 2f
        val minDim = min(w, h).toFloat()
        val orbRadius = minDim * 0.25f

        haloPaint.shader = RadialGradient(
            cx,
            cy,
            minDim * 0.5f,
            intArrayOf(
                Color.argb(120, 79, 70, 229),
                Color.argb(55, 6, 182, 212),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )

        corePaint.shader = LinearGradient(
            cx - orbRadius,
            cy - orbRadius,
            cx + orbRadius,
            cy + orbRadius,
            intArrayOf(
                Color.parseColor("#6366F1"),
                Color.parseColor("#4F46E5"),
                Color.parseColor("#06B6D4"),
            ),
            floatArrayOf(0f, 0.52f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val minDim = min(w, h)

        if (compact) {
            drawBars(canvas, cx, cy, minDim * 0.88f, minDim * 0.72f, energy)
            return
        }

        // Soft glowing halo breathing gently with phase
        val haloScale = 0.92f + 0.08f * sin(phase).toFloat()
        canvas.save()
        canvas.scale(haloScale, haloScale, cx, cy)
        canvas.drawCircle(cx, cy, minDim * 0.49f, haloPaint)
        canvas.restore()

        // Dual expanding sonar rings staggered 180 degrees apart
        val baseR = minDim * 0.25f
        val maxR = minDim * 0.48f
        for (i in 0..1) {
            val t = (ringPhase + i * 0.5f) % 1f
            val r = baseR + (maxR - baseR) * t
            val alpha = ((1f - t) * (1f - t) * 185f).toInt().coerceIn(0, 255)
            ringPaint.color = if (i == 0) {
                Color.argb(alpha, 99, 102, 241)
            } else {
                Color.argb(alpha, 6, 182, 212)
            }
            ringPaint.strokeWidth = (3.5f - t * 2f) * resources.displayMetrics.density.coerceAtLeast(1f)
            canvas.drawCircle(cx, cy, r, ringPaint)
        }

        // Core gradient orb with subtle heartbeat pulse
        val coreScale = 0.97f + 0.04f * sin(phase * 1.4f).toFloat()
        val orbR = baseR * coreScale
        canvas.drawCircle(cx, cy, orbR, corePaint)

        // Subtle crisp rim highlight
        ringPaint.color = Color.argb(90, 255, 255, 255)
        ringPaint.strokeWidth = 1.25f * resources.displayMetrics.density.coerceAtLeast(1f)
        canvas.drawCircle(cx, cy, orbR, ringPaint)

        // 5 dancing harmonic waveform bars inside the orb
        drawBars(canvas, cx, cy, orbR * 1.18f, orbR * 0.92f, energy)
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
