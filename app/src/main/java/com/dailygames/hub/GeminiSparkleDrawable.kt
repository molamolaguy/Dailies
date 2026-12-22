package com.dailygames.hub

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.sin

/**
 * Official Google Gemini 4-point star with a smooth, continuously flowing iridescent color wave.
 * Uses a single reusable Shader + Matrix (zero per-frame allocations) and pauses automatically
 * when hidden or stopped.
 */
class GeminiSparkleDrawable(private val sizePx: Int) : Drawable(), Animatable {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val starPath = Path()
    private val shaderMatrix = Matrix()
    private var gradient: LinearGradient? = null
    private var phase = 0f

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 3400L
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.RESTART
        interpolator = LinearInterpolator()
        addUpdateListener { anim ->
            phase = anim.animatedValue as Float
            invalidateSelf()
        }
    }

    init {
        setBounds(0, 0, sizePx, sizePx)
    }

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val w = bounds.width().coerceAtLeast(1).toFloat()
        val h = bounds.height().coerceAtLeast(1).toFloat()
        val sx = w / 24f
        val sy = h / 24f
        val ox = bounds.left.toFloat()
        val oy = bounds.top.toFloat()

        // Official Gemini 4-point concave cubic-Bezier star in 24x24 viewBox:
        // M12,1 C12,7.075 16.925,12 23,12 C16.925,12 12,16.925 12,23 C12,16.925 7.075,12 1,12 C7.075,12 12,7.075 12,1 Z
        starPath.reset()
        starPath.moveTo(ox + 12f * sx, oy + 1f * sy)
        starPath.cubicTo(ox + 12f * sx, oy + 7.075f * sy, ox + 16.925f * sx, oy + 12f * sy, ox + 23f * sx, oy + 12f * sy)
        starPath.cubicTo(ox + 16.925f * sx, oy + 12f * sy, ox + 12f * sx, oy + 16.925f * sy, ox + 12f * sx, oy + 23f * sy)
        starPath.cubicTo(ox + 12f * sx, oy + 16.925f * sy, ox + 7.075f * sx, oy + 12f * sy, ox + 1f * sx, oy + 12f * sy)
        starPath.cubicTo(ox + 7.075f * sx, oy + 12f * sy, ox + 12f * sx, oy + 7.075f * sy, ox + 12f * sx, oy + 1f * sy)
        starPath.close()

        val span = maxOf(w, h) * 1.45f
        gradient = LinearGradient(
            0f, 0f, span, span,
            intArrayOf(
                0xFF1BA1E3.toInt(),
                0xFF4285F4.toInt(),
                0xFF9B72CB.toInt(),
                0xFFD96570.toInt(),
                0xFF4285F4.toInt(),
                0xFF1BA1E3.toInt()
            ),
            floatArrayOf(0f, 0.22f, 0.48f, 0.72f, 0.88f, 1f),
            Shader.TileMode.MIRROR
        )
        paint.shader = gradient
    }

    override fun draw(canvas: Canvas) {
        val g = gradient ?: return
        val b = bounds
        val span = maxOf(b.width(), b.height()).coerceAtLeast(1) * 1.45f
        val angle = (sin(phase * 2.0 * PI) * 18.0).toFloat()
        val shift = phase * span * 2f
        shaderMatrix.reset()
        shaderMatrix.setTranslate(b.left - shift, b.top - shift * 0.55f)
        shaderMatrix.postRotate(angle, b.exactCenterX(), b.exactCenterY())
        g.setLocalMatrix(shaderMatrix)
        canvas.drawPath(starPath, paint)
    }

    private var desiredRunning = false
    private var burstEndListener: android.animation.Animator.AnimatorListener? = null

    private fun cancelBurstTimer() {
        burstEndListener?.let { animator.removeListener(it) }
        burstEndListener = null
    }

    fun playBurst(durationMs: Long = 1400L) {
        desiredRunning = false
        cancelBurstTimer()
        if (!isVisible) return
        val loops = ((durationMs + animator.duration - 1L) / animator.duration).toInt().coerceAtLeast(1)
        animator.cancel()
        animator.repeatCount = (loops - 1).coerceAtLeast(0)
        animator.duration = durationMs.coerceAtLeast(400L)
        val listener = object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                animator.removeListener(this)
                if (burstEndListener === this) burstEndListener = null
                animator.duration = 3400L
                animator.repeatCount = ValueAnimator.INFINITE
            }
        }
        burstEndListener = listener
        animator.addListener(listener)
        animator.start()
    }

    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        val changed = super.setVisible(visible, restart)
        if (visible) {
            if (desiredRunning && !animator.isStarted) animator.start()
        } else {
            cancelBurstTimer()
            if (animator.isStarted) animator.cancel()
        }
        return changed
    }

    override fun start() {
        desiredRunning = true
        cancelBurstTimer()
        animator.duration = 3400L
        animator.repeatCount = ValueAnimator.INFINITE
        if (isVisible && !animator.isStarted) animator.start()
    }

    override fun stop() {
        desiredRunning = false
        cancelBurstTimer()
        if (animator.isStarted) animator.cancel()
        animator.duration = 3400L
        animator.repeatCount = ValueAnimator.INFINITE
    }

    override fun isRunning(): Boolean = animator.isRunning

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java", ReplaceWith("PixelFormat.TRANSLUCENT", "android.graphics.PixelFormat"))
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Google Gemini "Neural Expressive" card background: a deep/clean surface base layered with
 * orbiting, breathing multi-color radial light orbs (Google Blue, Cyan, Violet, Coral, Amber)
 * and a luminous flowing edge glow (zero per-frame allocations).
 */
class GeminiAuroraDrawable(
    private val baseSurfaceColor: Int,
    private val cornerRadiusPx: Float,
    private val strokeWidthPx: Float,
    private val lightTheme: Boolean
) : Drawable(), Animatable {

    private val rectF = android.graphics.RectF()
    private val clipPath = Path()
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = baseSurfaceColor
    }
    private val orbPaints = Array(4) { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL } }
    private val orbMatrices = Array(4) { Matrix() }
    private val orbShaders = arrayOfNulls<android.graphics.RadialGradient>(4)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
    }
    private val borderMatrix = Matrix()
    private var borderShader: android.graphics.SweepGradient? = null
    private var phase = 0f

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 7200L
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.RESTART
        interpolator = LinearInterpolator()
        addUpdateListener { anim ->
            phase = anim.animatedValue as Float
            invalidateSelf()
        }
    }

    private fun withAlpha(rgb: Int, a: Int) = (rgb and 0x00FFFFFF) or (a shl 24)

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val inset = strokeWidthPx * 0.5f
        rectF.set(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset)
        clipPath.reset()
        clipPath.addRoundRect(rectF, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)

        val w = bounds.width().coerceAtLeast(1).toFloat()
        val h = bounds.height().coerceAtLeast(1).toFloat()
        val r = maxOf(w, h) * 0.72f
        val orbAlpha = if (lightTheme) 0x38 else 0x52
        val orbColors = intArrayOf(0x4285F4, 0x24C1E0, 0x9B72CB, 0xEA4335)

        for (i in 0 until 4) {
            val shader = android.graphics.RadialGradient(
                0f, 0f, r,
                intArrayOf(
                    withAlpha(orbColors[i], orbAlpha),
                    withAlpha(orbColors[i], (orbAlpha * 0.42f).toInt()),
                    0x00000000
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            orbShaders[i] = shader
            orbPaints[i].shader = shader
        }

        val borderAlpha = if (lightTheme) 0xD8 else 0xE6
        borderShader = android.graphics.SweepGradient(
            bounds.exactCenterX(),
            bounds.exactCenterY(),
            intArrayOf(
                withAlpha(0x24C1E0, borderAlpha),
                withAlpha(0x4285F4, borderAlpha),
                withAlpha(0x9B72CB, borderAlpha),
                withAlpha(0xEA4335, borderAlpha),
                withAlpha(0xFBBC04, (borderAlpha * 0.9f).toInt()),
                withAlpha(0x34A853, (borderAlpha * 0.85f).toInt()),
                withAlpha(0x24C1E0, borderAlpha)
            ),
            floatArrayOf(0f, 0.18f, 0.38f, 0.58f, 0.74f, 0.88f, 1f)
        )
        borderPaint.shader = borderShader
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().coerceAtLeast(1).toFloat()
        val h = b.height().coerceAtLeast(1).toFloat()
        val t = phase * 2.0 * PI

        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawRoundRect(rectF, cornerRadiusPx, cornerRadiusPx, basePaint)

        // 4 softly orbiting Neural Expressive light blooms
        val centers = arrayOf(
            floatArrayOf(b.left + w * (0.22f + 0.18f * kotlin.math.cos(t).toFloat()), b.top + h * (0.25f + 0.22f * sin(t).toFloat())),
            floatArrayOf(b.left + w * (0.80f + 0.16f * sin(t + 1.4).toFloat()), b.top + h * (0.28f + 0.20f * kotlin.math.cos(t + 1.4).toFloat())),
            floatArrayOf(b.left + w * (0.68f + 0.18f * kotlin.math.cos(t + 2.8).toFloat()), b.top + h * (0.82f + 0.18f * sin(t + 2.8).toFloat())),
            floatArrayOf(b.left + w * (0.25f + 0.16f * sin(t + 4.2).toFloat()), b.top + h * (0.78f + 0.18f * kotlin.math.cos(t + 4.2).toFloat()))
        )
        for (i in 0 until 4) {
            val shader = orbShaders[i] ?: continue
            orbMatrices[i].reset()
            orbMatrices[i].setTranslate(centers[i][0], centers[i][1])
            shader.setLocalMatrix(orbMatrices[i])
            canvas.drawRect(rectF, orbPaints[i])
        }
        canvas.restore()

        borderShader?.let { shader ->
            borderMatrix.reset()
            borderMatrix.setRotate(phase * 360f, b.exactCenterX(), b.exactCenterY())
            shader.setLocalMatrix(borderMatrix)
            canvas.drawRoundRect(rectF, cornerRadiusPx, cornerRadiusPx, borderPaint)
        }
    }

    private var desiredRunning = false
    private var burstEndListener: android.animation.Animator.AnimatorListener? = null

    private fun cancelBurstTimer() {
        burstEndListener?.let { animator.removeListener(it) }
        burstEndListener = null
    }

    fun playBurst(durationMs: Long = 900L) {
        desiredRunning = false
        cancelBurstTimer()
        if (!isVisible) return
        animator.cancel()
        animator.repeatCount = 0
        animator.duration = durationMs.coerceAtLeast(300L)
        val listener = object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) {
                animator.removeListener(this)
                if (burstEndListener === this) burstEndListener = null
                animator.duration = 7200L
                animator.repeatCount = ValueAnimator.INFINITE
            }
        }
        burstEndListener = listener
        animator.addListener(listener)
        animator.start()
    }

    override fun setVisible(visible: Boolean, restart: Boolean): Boolean {
        val changed = super.setVisible(visible, restart)
        if (visible) {
            if (desiredRunning && !animator.isStarted) animator.start()
        } else {
            cancelBurstTimer()
            if (animator.isStarted) animator.cancel()
        }
        return changed
    }

    override fun start() {
        desiredRunning = true
        cancelBurstTimer()
        animator.duration = 7200L
        animator.repeatCount = ValueAnimator.INFINITE
        if (isVisible && !animator.isStarted) animator.start()
    }

    override fun stop() {
        desiredRunning = false
        cancelBurstTimer()
        if (animator.isStarted) animator.cancel()
        animator.duration = 7200L
        animator.repeatCount = ValueAnimator.INFINITE
    }

    override fun isRunning(): Boolean = animator.isRunning

    override fun setAlpha(alpha: Int) {
        basePaint.alpha = alpha
        orbPaints.forEach { it.alpha = alpha }
        borderPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        basePaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java", ReplaceWith("PixelFormat.TRANSLUCENT", "android.graphics.PixelFormat"))
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

