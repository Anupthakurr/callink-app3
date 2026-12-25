package com.callmind.ai.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import com.callmind.ai.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * High-precision 4-second native 60/120 FPS launch animation built from the exact original
 * GoCall logo layers on a pure white background (`#FFFFFF`).
 *
 * Timeline (0.00s .. 4.00s):
 *  - 0.02–0.90s: Gradient `G` draws itself with a glowing stroke edge; handset pops in.
 *  - 0.54–1.20s: AI robot mascot pops up from behind the `G`, followed by 3 blue sparks.
 *  - 1.04–3.45s: Soundwave bars animate live and smoothly settle to exact original height.
 *  - 1.06–2.18s: `Gocall` wordmark fades in with a blue-to-purple diagonal light sweep.
 *  - 1.15–3.18s: Robot's cyan eyes glow softly and blink naturally.
 *  - 1.72–2.32s: Tagline fades in smoothly.
 *  - 3.45–4.00s: Complete crisp static GoCall logo rests cleanly.
 */
class GoCallSplashView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private data class Layer(val bmp: Bitmap, val x: Float, val y: Float, val w: Float, val h: Float)

    private val logoW = 1356f
    private val logoH = 528f

    private val gLayer = load(R.drawable.gc_anim_g, 7f, 174f, 384f, 346f)
    private val hsLayer = load(R.drawable.gc_anim_handset, 94f, 267f, 192f, 182f)
    private val rbLayer = load(R.drawable.gc_anim_robot, 198f, 8f, 295f, 251f)
    private val wmLayer = load(R.drawable.gc_anim_wordmark, 476f, 221f, 705f, 195f)
    private val tlLayer = load(R.drawable.gc_anim_tagline, 412f, 448f, 935f, 57f)
    private val sparkLayers = listOf(
        load(R.drawable.gc_anim_spark_0, 483f, 54f, 38f, 49f),
        load(R.drawable.gc_anim_spark_1, 501f, 83f, 57f, 40f),
        load(R.drawable.gc_anim_spark_2, 510f, 130f, 53f, 23f),
    )
    private val barLayers = listOf(
        load(R.drawable.gc_anim_bar_0, 1198f, 309f, 22f, 55f),
        load(R.drawable.gc_anim_bar_1, 1230f, 286f, 21f, 99f),
        load(R.drawable.gc_anim_bar_2, 1262f, 256f, 22f, 159f),
        load(R.drawable.gc_anim_bar_3, 1294f, 280f, 23f, 112f),
        load(R.drawable.gc_anim_bar_4, 1326f, 308f, 22f, 56f),
    )

    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
    }
    private val visorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(1, 17, 84)
        style = Paint.Style.FILL
    }
    private val arcPath = Path()
    private val drawRect = RectF()
    private val gArcRect = RectF()

    private var elapsedSec = 0f
    private var animator: ValueAnimator? = null
    private var onComplete: (() -> Unit)? = null

    private fun load(resId: Int, x: Float, y: Float, w: Float, h: Float): Layer =
        Layer(BitmapFactory.decodeResource(resources, resId), x, y, w, h)

    fun startSequence(onFinished: () -> Unit) {
        onComplete = onFinished
        stopSequence()
        elapsedSec = 0f
        animator = ValueAnimator.ofFloat(0f, DURATION_SEC).apply {
            duration = (DURATION_SEC * 1000f).toLong()
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                elapsedSec = va.animatedValue as Float
                invalidate()
                if (elapsedSec >= DURATION_SEC - 0.001f) {
                    val cb = onComplete
                    onComplete = null
                    cb?.invoke()
                }
            }
            start()
        }
    }

    fun stopSequence() {
        animator?.cancel()
        animator = null
    }

    override fun onDetachedFromWindow() {
        stopSequence()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        canvas.drawColor(Color.WHITE)

        val t = elapsedSec
        val targetW = vw * 0.88f
        val targetH = vh * 0.42f
        val scale = min(targetW / logoW, targetH / logoH)
        val rw = logoW * scale
        val rh = logoH * scale
        val ox = (vw - rw) / 2f
        val oy = (vh - rh) / 2f

        // Subtle ambient blue-to-purple radial glow behind logo
        val ambEnv = easeOutCubic(t / 0.85f) * if (t > 3.5f) 0.85f else (0.85f + 0.15f * sin(t * PI).toFloat())
        drawAmbientGlow(canvas, vw, vh, ambEnv)

        canvas.save()
        canvas.translate(ox, oy)
        canvas.scale(scale, scale)

        // 1. Robot mascot pops up BEHIND the G ring (0.54s..1.18s)
        if (t >= 0.54f) {
            val rt = easeOutBack((t - 0.54f) / 0.64f, 1.35f)
            val rOp = easeOutCubic((t - 0.54f) / 0.28f)
            var dy = (1f - rt) * 140f
            if (t in 1.20f..3.45f) {
                val env = sin(clamp01((t - 1.20f) / 2.25f) * PI).toFloat()
                dy -= sin((t - 1.20f) * 3.1f) * 3f * env
            }
            canvas.save()
            canvas.translate(0f, dy)
            drawLayer(canvas, rbLayer, rOp)
            drawRobotEyeGlowAndBlink(canvas, t)
            canvas.restore()
        }

        // 2. Three blue signal sparks pop out sequentially (0.94s..1.34s)
        sparkLayers.forEachIndexed { idx, sp ->
            val st = 0.94f + idx * 0.09f
            if (t >= st) {
                val p = easeOutBack((t - st) / 0.34f, 1.6f)
                val op = easeOutCubic((t - st) / 0.16f)
                val cx = sp.x + sp.w / 2f
                val cy = sp.y + sp.h / 2f
                val sc = 0.35f + 0.65f * p
                canvas.save()
                canvas.translate((1f - clamp01(p)) * -16f, (1f - clamp01(p)) * 10f)
                canvas.scale(sc, sc, cx, cy)
                drawLayer(canvas, sp, op)
                canvas.restore()
            }
        }

        // 3. Gradient G draws smoothly clockwise with glowing tip (0.02s..0.90s)
        if (t >= 0.02f) {
            val gp = easeInOutCubic((t - 0.02f) / 0.88f)
            if (gp >= 0.995f) {
                drawLayer(canvas, gLayer, 1f)
            } else {
                val gcx = 182f
                val gcy = 342f
                val rad = 290f
                gArcRect.set(gcx - rad, gcy - rad, gcx + rad, gcy + rad)
                arcPath.reset()
                arcPath.moveTo(gcx, gcy)
                val sweep = -355f * gp
                arcPath.arcTo(gArcRect, -48f, sweep, false)
                arcPath.close()
                canvas.save()
                canvas.clipPath(arcPath)
                drawLayer(canvas, gLayer, 1f)
                canvas.restore()

                // Soft glowing leading spark along outer ring arc
                val tipDeg = (-48f + sweep) * (PI / 180.0)
                val tipX = gcx + cos(tipDeg).toFloat() * 142f
                val tipY = gcy + sin(tipDeg).toFloat() * 142f
                val sparkAlpha = (sin(gp * PI).toFloat() * 185f).toInt().coerceIn(0, 200)
                glowPaint.shader = RadialGradient(
                    tipX, tipY, 44f,
                    intArrayOf(
                        Color.argb(sparkAlpha, 220, 252, 255),
                        Color.argb((sparkAlpha * 0.65f).toInt(), 6, 182, 212),
                        Color.TRANSPARENT,
                    ),
                    floatArrayOf(0f, 0.45f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(tipX, tipY, 44f, glowPaint)
                glowPaint.shader = null
            }
        }

        // 4. Phone handset inside G (0.28s..0.82s)
        if (t >= 0.28f) {
            val hp = easeOutBack((t - 0.28f) / 0.52f, 1.35f)
            val op = easeOutCubic((t - 0.28f) / 0.28f)
            val sc = 0.55f + 0.45f * hp
            canvas.save()
            canvas.scale(sc, sc, hsLayer.x + hsLayer.w / 2f, hsLayer.y + hsLayer.h / 2f)
            drawLayer(canvas, hsLayer, op)
            canvas.restore()
        }

        // 5. Gocall wordmark fades in with subtle blue-to-purple light sweep (1.06s..2.22s)
        if (t >= 1.06f) {
            val op = easeOutCubic((t - 1.06f) / 0.58f)
            val dy = (1f - easeOutCubic((t - 1.06f) / 0.62f)) * 18f
            canvas.save()
            canvas.translate(0f, dy)
            if (t in 1.18f..2.22f) {
                val saveId = canvas.saveLayer(wmLayer.x, wmLayer.y, wmLayer.x + wmLayer.w, wmLayer.y + wmLayer.h, null)
                drawLayer(canvas, wmLayer, op)
                val swp = easeInOutCubic((t - 1.18f) / 0.92f)
                val center = wmLayer.x - 90f + swp * (wmLayer.w + 180f)
                sweepPaint.shader = LinearGradient(
                    center - 110f, wmLayer.y, center + 110f, wmLayer.y + wmLayer.h,
                    intArrayOf(
                        Color.TRANSPARENT,
                        Color.argb(115, 56, 189, 248),
                        Color.argb(120, 124, 58, 237),
                        Color.TRANSPARENT,
                    ),
                    floatArrayOf(0f, 0.45f, 0.58f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawRect(wmLayer.x, wmLayer.y, wmLayer.x + wmLayer.w, wmLayer.y + wmLayer.h, sweepPaint)
                sweepPaint.shader = null
                canvas.restoreToCount(saveId)
            } else {
                drawLayer(canvas, wmLayer, op)
            }
            canvas.restore()
        }

        // 6. Five soundwave bars animate continuously, settling seamlessly at 1.0x by 3.45s
        barLayers.forEachIndexed { idx, br ->
            val bs = 1.04f + idx * 0.055f
            if (t >= bs) {
                val bIn = easeOutBack((t - bs) / 0.36f, 1.3f)
                val wave = if (t < 3.45f) {
                    val liveEnv = clamp01((t - (bs + 0.20f)) / 0.35f) * (1f - easeInOutCubic((t - 2.95f) / 0.50f))
                    1f + liveEnv * 0.42f * sin((t - 1.15f) * (7.2f + idx * 0.65f) + idx * 1.15f)
                } else {
                    1f
                }
                val sy = (0.2f + 0.8f * bIn) * wave
                val op = easeOutCubic((t - bs) / 0.18f)
                val cx = br.x + br.w / 2f
                val cy = br.y + br.h / 2f
                canvas.save()
                canvas.scale(1f, sy.coerceAtLeast(0.15f), cx, cy)
                drawLayer(canvas, br, op)
                canvas.restore()
            }
        }

        // 7. Tagline fades in cleanly (1.72s..2.32s)
        if (t >= 1.72f) {
            val op = easeOutCubic((t - 1.72f) / 0.58f)
            val dy = (1f - easeOutCubic((t - 1.72f) / 0.62f)) * 14f
            canvas.save()
            canvas.translate(0f, dy)
            drawLayer(canvas, tlLayer, op)
            canvas.restore()
        }

        canvas.restore()
    }

    private fun drawAmbientGlow(canvas: Canvas, vw: Float, vh: Float, env: Float) {
        if (env <= 0.01f) return
        val rBlue = min(vw, vh) * 0.62f
        glowPaint.shader = RadialGradient(
            vw * 0.32f, vh * 0.49f, rBlue,
            intArrayOf(Color.argb((28 * env).toInt(), 14, 165, 233), Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(vw * 0.32f, vh * 0.49f, rBlue, glowPaint)

        val rViolet = min(vw, vh) * 0.60f
        glowPaint.shader = RadialGradient(
            vw * 0.68f, vh * 0.52f, rViolet,
            intArrayOf(Color.argb((24 * env).toInt(), 109, 40, 217), Color.TRANSPARENT),
            null, Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(vw * 0.68f, vh * 0.52f, rViolet, glowPaint)
        glowPaint.shader = null
    }

    private fun drawRobotEyeGlowAndBlink(canvas: Canvas, t: Float) {
        val eyes = listOf(320.2f to 143.9f, 394.4f to 164.8f)
        val glowPulse = if (t in 1.15f..2.40f) {
            sin(clamp01((t - 1.15f) / 1.25f) * PI).toFloat()
        } else 0f

        if (glowPulse > 0.01f) {
            val ga = (glowPulse * 115f).toInt().coerceIn(0, 125)
            for ((ex, ey) in eyes) {
                glowPaint.shader = RadialGradient(
                    ex, ey, 34f,
                    intArrayOf(Color.argb(ga, 0, 229, 255), Color.TRANSPARENT),
                    null, Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(ex, ey, 34f, glowPaint)
            }
            glowPaint.shader = null
        }

        // Subtle visor eyelid blink (1.52..1.82s and 2.92..3.18s)
        var blink = 0f
        for ((b0, b1) in listOf(1.52f to 1.82f, 2.92f to 3.18f)) {
            if (t in b0..b1) {
                val u = (t - b0) / (b1 - b0)
                blink = maxOf(blink, sin(u * PI).toFloat().pow(1.4f))
            }
        }
        if (blink > 0.02f) {
            canvas.save()
            canvas.rotate(14f, 357f, 154f)
            val lidH = 38f * blink
            canvas.drawRoundRect(290f, 134f, 424f, 134f + lidH, 10f, 10f, visorPaint)
            canvas.restore()
        }
    }

    private fun drawLayer(canvas: Canvas, layer: Layer, opacity: Float) {
        if (opacity <= 0.004f) return
        bmpPaint.alpha = (clamp01(opacity) * 255f).toInt()
        drawRect.set(layer.x, layer.y, layer.x + layer.w, layer.y + layer.h)
        canvas.drawBitmap(layer.bmp, null, drawRect, bmpPaint)
    }

    private fun clamp01(v: Float): Float = v.coerceIn(0f, 1f)
    private fun easeOutCubic(t: Float): Float { val u = clamp01(t); return 1f - (1f - u) * (1f - u) * (1f - u) }
    private fun easeInOutCubic(t: Float): Float {
        val u = clamp01(t)
        return if (u < 0.5f) 4f * u * u * u else 1f - (-2f * u + 2f).pow(3) / 2f
    }
    private fun easeOutBack(t: Float, s: Float): Float {
        val u = clamp01(t) - 1f
        return 1f + (s + 1f) * u * u * u + s * u * u
    }

    companion object {
        const val DURATION_SEC = 4.0f
    }
}
