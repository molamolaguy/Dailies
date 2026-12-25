package com.dailygames.hub

import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.Color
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
import kotlin.math.cos
import kotlin.math.sin

/**
 * Official Google Gemini 4-point star with a smooth, continuously flowing iridescent color wave.
 * Adapts stop luminance to Light vs Dark/AMOLED surfaces so the star pops crisply on pastel pills
 * as well as dark/pitch-black surfaces, with zero per-frame heap allocations.
 */
class GeminiSparkleDrawable(
    private val sizePx: Int,
    lightTheme: Boolean = false
) : Drawable(), Animatable {

    private var isLightTheme: Boolean = lightTheme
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

    fun setLightTheme(light: Boolean) {
        if (isLightTheme == light) return
        isLightTheme = light
        rebuildGradient(bounds)
        invalidateSelf()
    }

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    private fun rebuildGradient(bounds: Rect) {
        val w = bounds.width().coerceAtLeast(1).toFloat()
        val h = bounds.height().coerceAtLeast(1).toFloat()
        val span = maxOf(w, h) * 1.45f
        val stops = if (isLightTheme) {
            // Deeper jewel-toned neural stops for crisp contrast on Light pastel pills & cards
            intArrayOf(
                0xFF0E87C9.toInt(),
                0xFF2563EB.toInt(),
                0xFF7E4BC4.toInt(),
                0xFFC94A5A.toInt(),
                0xFF2563EB.toInt(),
                0xFF0E87C9.toInt()
            )
        } else {
            intArrayOf(
                0xFF1BA1E3.toInt(),
                0xFF4285F4.toInt(),
                0xFF9B72CB.toInt(),
                0xFFD96570.toInt(),
                0xFF4285F4.toInt(),
                0xFF1BA1E3.toInt()
            )
        }
        gradient = LinearGradient(
            0f, 0f, span, span,
            stops,
            floatArrayOf(0f, 0.22f, 0.48f, 0.72f, 0.88f, 1f),
            Shader.TileMode.MIRROR
        )
        paint.shader = gradient
    }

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

        rebuildGradient(bounds)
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
 * Theme-adaptive Google Gemini "Neural Expressive" card background:
 * - **Light**: Matches the app's Light theme surface (`#FEF7FF` / Dynamic / Gold / Ruby / preset)
 *   layered with pearlescent pastel neural blooms that keep the reading canvas bright and crisp.
 * - **Dark**: Matches the app's Dark theme container/surface (`#121118`–`#211E2B` / Dynamic / Gold / Ruby / preset)
 *   layered with ambient neural aurora orbs harmonized with [accentColor].
 * - **AMOLED**: True `#000000` pitch-black interior canvas with perimeter-hugging neural corner blooms
 *   and a luminous flowing edge glow so OLED center pixels remain true black.
 * Zero per-frame heap allocations.
 */
class GeminiAuroraDrawable(
    private val baseSurfaceColor: Int,
    private val cornerRadiusPx: Float,
    private val strokeWidthPx: Float,
    private val lightTheme: Boolean,
    private val amoledTheme: Boolean = false,
    private val accentColor: Int = 0xFF4285F4.toInt()
) : Drawable(), Animatable {

    private val rectF = android.graphics.RectF()
    private val clipPath = Path()
    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = if (amoledTheme) Color.BLACK else baseSurfaceColor
    }
    private val orbPaints = Array(4) { Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL } }
    private val orbMatrices = Array(4) { Matrix() }
    private val orbShaders = arrayOfNulls<android.graphics.RadialGradient>(4)
    private val orbCenterX = FloatArray(4)
    private val orbCenterY = FloatArray(4)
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

    private fun withAlpha(rgb: Int, a: Int) = (rgb and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)

    private fun mixRgb(c1: Int, c2: Int, weight2: Float): Int {
        val w2 = weight2.coerceIn(0f, 1f)
        val w1 = 1f - w2
        val r = (Color.red(c1) * w1 + Color.red(c2) * w2 + 0.5f).toInt().coerceIn(0, 255)
        val g = (Color.green(c1) * w1 + Color.green(c2) * w2 + 0.5f).toInt().coerceIn(0, 255)
        val b = (Color.blue(c1) * w1 + Color.blue(c2) * w2 + 0.5f).toInt().coerceIn(0, 255)
        return (r shl 16) or (g shl 8) or b
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        val inset = strokeWidthPx * 0.5f
        rectF.set(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset)
        clipPath.reset()
        clipPath.addRoundRect(rectF, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)

        val w = bounds.width().coerceAtLeast(1).toFloat()
        val h = bounds.height().coerceAtLeast(1).toFloat()
        val accentRgb = accentColor and 0x00FFFFFF

        val orbRadius = when {
            amoledTheme -> minOf(w, h) * 0.56f
            lightTheme -> maxOf(w, h) * 0.58f
            else -> maxOf(w, h) * 0.64f
        }
        val orbAlpha = when {
            amoledTheme -> 0x36
            lightTheme -> 0x24
            else -> 0x3E
        }
        // Weave the app's active theme accent into the 4 Gemini Neural Expressive aurora pools
        val orbColors = when {
            lightTheme -> intArrayOf(
                mixRgb(0x3B82F6, accentRgb, 0.55f),
                0x18B7D9,
                mixRgb(0x9B72CB, accentRgb, 0.35f),
                mixRgb(0xE86A7A, accentRgb, 0.30f)
            )
            amoledTheme -> intArrayOf(
                mixRgb(0x4285F4, accentRgb, 0.65f),
                0x24C1E0,
                mixRgb(0xA855F7, accentRgb, 0.40f),
                mixRgb(0xE05268, accentRgb, 0.35f)
            )
            else -> intArrayOf(
                mixRgb(0x4285F4, accentRgb, 0.60f),
                0x24C1E0,
                mixRgb(0x9B72CB, accentRgb, 0.38f),
                mixRgb(0xE05A6D, accentRgb, 0.32f)
            )
        }

        for (i in 0 until 4) {
            val shader = if (amoledTheme) {
                // Steep perimeter falloff on AMOLED so the center reading area stays true #000000 OLED black
                android.graphics.RadialGradient(
                    0f, 0f, orbRadius,
                    intArrayOf(
                        withAlpha(orbColors[i], orbAlpha),
                        withAlpha(orbColors[i], (orbAlpha * 0.38f).toInt()),
                        withAlpha(orbColors[i], (orbAlpha * 0.08f).toInt()),
                        0x00000000
                    ),
                    floatArrayOf(0f, 0.36f, 0.72f, 1f),
                    Shader.TileMode.CLAMP
                )
            } else {
                android.graphics.RadialGradient(
                    0f, 0f, orbRadius,
                    intArrayOf(
                        withAlpha(orbColors[i], orbAlpha),
                        withAlpha(orbColors[i], (orbAlpha * 0.40f).toInt()),
                        0x00000000
                    ),
                    floatArrayOf(0f, 0.48f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            orbShaders[i] = shader
            orbPaints[i].shader = shader
        }

        val borderAlpha = when {
            amoledTheme -> 0xEE
            lightTheme -> 0xCC
            else -> 0xE6
        }
        val primaryBorderStop = mixRgb(0x4285F4, accentRgb, 0.65f)
        val violetBorderStop = mixRgb(0x9B72CB, accentRgb, 0.35f)
        borderShader = android.graphics.SweepGradient(
            bounds.exactCenterX(),
            bounds.exactCenterY(),
            intArrayOf(
                withAlpha(0x24C1E0, borderAlpha),
                withAlpha(primaryBorderStop, borderAlpha),
                withAlpha(violetBorderStop, borderAlpha),
                withAlpha(0xEA4335, (borderAlpha * 0.92f).toInt()),
                withAlpha(0xFBBC04, (borderAlpha * 0.88f).toInt()),
                withAlpha(primaryBorderStop, (borderAlpha * 0.92f).toInt()),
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

        if (amoledTheme) {
            // Perimeter/corner-hugging aurora drift: keeps center pixels pitch-black #000000
            orbCenterX[0] = b.left + w * (0.06f + 0.08f * cos(t).toFloat())
            orbCenterY[0] = b.top + h * (0.08f + 0.10f * sin(t).toFloat())
            orbCenterX[1] = b.left + w * (0.94f + 0.06f * sin(t + 1.4).toFloat())
            orbCenterY[1] = b.top + h * (0.10f + 0.10f * cos(t + 1.4).toFloat())
            orbCenterX[2] = b.left + w * (0.90f + 0.08f * cos(t + 2.8).toFloat())
            orbCenterY[2] = b.top + h * (0.92f + 0.08f * sin(t + 2.8).toFloat())
            orbCenterX[3] = b.left + w * (0.08f + 0.08f * sin(t + 4.2).toFloat())
            orbCenterY[3] = b.top + h * (0.90f + 0.10f * cos(t + 4.2).toFloat())
        } else {
            orbCenterX[0] = b.left + w * (0.18f + 0.16f * cos(t).toFloat())
            orbCenterY[0] = b.top + h * (0.20f + 0.18f * sin(t).toFloat())
            orbCenterX[1] = b.left + w * (0.84f + 0.14f * sin(t + 1.4).toFloat())
            orbCenterY[1] = b.top + h * (0.22f + 0.18f * cos(t + 1.4).toFloat())
            orbCenterX[2] = b.left + w * (0.74f + 0.16f * cos(t + 2.8).toFloat())
            orbCenterY[2] = b.top + h * (0.84f + 0.16f * sin(t + 2.8).toFloat())
            orbCenterX[3] = b.left + w * (0.20f + 0.14f * sin(t + 4.2).toFloat())
            orbCenterY[3] = b.top + h * (0.82f + 0.16f * cos(t + 4.2).toFloat())
        }

        for (i in 0 until 4) {
            val shader = orbShaders[i] ?: continue
            orbMatrices[i].reset()
            orbMatrices[i].setTranslate(orbCenterX[i], orbCenterY[i])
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
