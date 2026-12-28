package com.blueocean.ai.assistant

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.sin

/**
 * Lightweight native Android Canvas view rendering BlueOcean's dark-blue pelagic bottom horizon
 * glow and animated bioluminescent cyan wave arc over ANY app screen inside VoiceInteractionSession.
 */
class PelagicGlowView(context: Context) : View(context) {

    private var phase = 0f
    private var animator: ValueAnimator? = null

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowMatrix = android.graphics.Matrix()
    private var glowCenterX = 0f
    private var glowCenterY = 0f
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        strokeCap = Paint.Cap.ROUND
    }
    private val wavePath = Path()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val wf = w.toFloat()
        val hf = h.toFloat()
        glowCenterX = wf * 0.5f
        glowCenterY = hf * 1.05f
        bgPaint.shader = LinearGradient(
            0f, 0f, 0f, hf,
            intArrayOf(
                Color.TRANSPARENT,
                Color.argb(190, 4, 14, 34),
                Color.argb(242, 6, 22, 54),
                Color.argb(252, 3, 12, 30)
            ),
            floatArrayOf(0f, 0.25f, 0.70f, 1f),
            Shader.TileMode.CLAMP
        )
        glowPaint.shader = RadialGradient(
            glowCenterX,
            glowCenterY,
            wf * 0.72f,
            intArrayOf(
                Color.argb(150, 56, 189, 248),
                Color.argb(110, 29, 78, 216),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
        val baseY = hf - 10f
        wavePaint.shader = LinearGradient(
            0f, baseY, wf, baseY,
            intArrayOf(
                Color.TRANSPARENT,
                Color.argb(220, 56, 189, 248),
                Color.argb(245, 125, 211, 252),
                Color.argb(220, 14, 165, 233),
                Color.TRANSPARENT
            ),
            null,
            Shader.TileMode.CLAMP
        )
    }

    fun startAnimation() {
        if (animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(0f, (2.0 * PI).toFloat()).apply {
            duration = 2800L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun stopAnimation() {
        animator?.cancel()
        animator = null
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // Deep pelagic dark-blue gradient rising smoothly from bottom edge
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        // Pulsing sapphire-cyan pelagic radial bloom along the bottom horizon
        val pulse = 0.85f + 0.15f * sin(phase.toDouble()).toFloat()
        glowMatrix.reset()
        glowMatrix.setScale(pulse, pulse, glowCenterX, glowCenterY)
        glowPaint.shader?.setLocalMatrix(glowMatrix)
        canvas.drawRect(0f, 0f, w, h, glowPaint)

        // Animated cyan wave horizon line near the bottom edge
        wavePath.reset()
        val baseY = h - 10f
        val steps = 36
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val x = w * t
            val env = sin(t * PI).toFloat()
            val y = baseY - env * (7f + 5f * sin((t * 4f * PI + phase).toDouble()).toFloat())
            if (i == 0) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
        }
        canvas.drawPath(wavePath, wavePaint)
    }
}
