package com.blueocean.ai.assistant

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.sin

/**
 * Full-screen Gemini / Apple-Intelligence-style animated luminous edge glow rendered with
 * Android 14+ AGSL RuntimeShader outside any clipped container so the entire display perimeter
 * shimmers cleanly without dimming or obscuring the active app.
 */
class PelagicGlowView(context: Context) : View(context) {

    private var phase = 0f
    private var animator: ValueAnimator? = null
    private val shaderPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var runtimeShader: RuntimeShader? = null

    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    companion object {
        private const val AGSL_EDGE_GLOW = """
            uniform float2 iResolution;
            uniform float iTime;
            uniform float iDensity;

            half4 main(float2 fragCoord) {
                float2 uv = fragCoord / max(iResolution, float2(1.0));
                float dLeft = fragCoord.x;
                float dRight = iResolution.x - fragCoord.x;
                float dTop = fragCoord.y;
                float dBottom = iResolution.y - fragCoord.y;
                float minEdge = min(min(dLeft, dRight), min(dTop, dBottom));

                // Smooth luminous ribbon along screen perimeter + deeper bottom horizon bloom
                float borderWidth = 10.0 * iDensity;
                float edgeGlow = exp(-minEdge / borderWidth);
                float bottomBloom = exp(-dBottom / (96.0 * iDensity)) * 0.52;

                float angle = atan(uv.y - 0.5, uv.x - 0.5);
                float wave1 = 0.5 + 0.5 * sin(angle * 2.0 + iTime * 1.4);
                float wave2 = 0.5 + 0.5 * cos(angle * 3.0 - iTime * 1.1 + uv.x * 3.14);

                half3 cyan = half3(0.22, 0.74, 0.97);
                half3 sapphire = half3(0.15, 0.39, 0.92);
                half3 starlight = half3(0.49, 0.83, 0.99);

                half3 col = mix(sapphire, cyan, half(wave1));
                col = mix(col, starlight, half(wave2 * 0.45));

                float alpha = clamp(edgeGlow * 0.82 + bottomBloom, 0.0, 0.88);
                return half4(col * half(alpha), half(alpha));
            }
        """
    }

    init {
        isClickable = false
        isFocusable = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runtimeShader = runCatching { RuntimeShader(AGSL_EDGE_GLOW) }.getOrNull()
            runtimeShader?.let { shaderPaint.shader = it }
        }
        fallbackPaint.strokeWidth = 6f * resources.displayMetrics.density
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runtimeShader?.setFloatUniform("iResolution", w.toFloat(), h.toFloat())
            runtimeShader?.setFloatUniform("iDensity", resources.displayMetrics.density)
        }
        fallbackPaint.shader = LinearGradient(
            0f, h.toFloat(), w.toFloat(), 0f,
            intArrayOf(
                Color.argb(210, 56, 189, 248),
                Color.argb(220, 37, 99, 235),
                Color.argb(210, 125, 211, 252)
            ),
            null,
            Shader.TileMode.CLAMP
        )
    }

    fun startAnimation() {
        if (animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(0f, (2.0 * PI).toFloat()).apply {
            duration = 3200L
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

        val shader = runtimeShader
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && shader != null) {
            shader.setFloatUniform("iTime", phase)
            canvas.drawRect(0f, 0f, w, h, shaderPaint)
            return
        }

        // Clean Canvas fallback if AGSL is unavailable
        val pulse = 0.72f + 0.28f * sin(phase.toDouble()).toFloat()
        fallbackPaint.alpha = (210 * pulse).toInt().coerceIn(80, 230)
        val pad = fallbackPaint.strokeWidth * 0.5f
        canvas.drawRoundRect(pad, pad, w - pad, h - pad, 36f, 36f, fallbackPaint)
    }
}
