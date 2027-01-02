package com.blueocean.ai.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.blueocean.ai.ui.theme.BlueOceanColors
import kotlin.math.PI
import kotlin.math.sin

/**
 * Pure two-stroke BlueOcean app-icon wave emblem with zero borders, zero background,
 * and zero touch handlers. Shared by BlueWaveLogo (header/mini-bar) and VoiceCallOverlay
 * (centered borderless reactive voice wave).
 */
@Composable
fun ReactiveBlueWaveGlyph(
    phase: Float,
    amplitudeFraction: Float,
    size: Dp = 172.dp,
    alpha: Float = 1f,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val amp = h * amplitudeFraction.coerceIn(0.015f, 0.145f)

        val crestPath = Path().apply {
            val steps = 36
            for (i in 0..steps) {
                val t = i.toFloat() / steps
                val x = w * (0.08f + 0.84f * t)
                val baseCurve = h * (0.62f - 0.30f * sin(t * PI.toFloat()))
                val ripple = sin(t * 5.5f - phase) * amp
                val y = baseCurve + ripple
                if (i == 0) moveTo(x, y) else lineTo(x, y)
            }
        }

        val underPath = Path().apply {
            val steps = 32
            for (i in 0..steps) {
                val t = i.toFloat() / steps
                val x = w * (0.16f + 0.72f * t)
                val baseCurve = h * (0.76f - 0.16f * sin(t * PI.toFloat()))
                val ripple = sin(t * 4.5f - phase + 1.1f) * (amp * 0.75f)
                val y = baseCurve + ripple
                if (i == 0) moveTo(x, y) else lineTo(x, y)
            }
        }

        drawPath(
            path = crestPath,
            brush = Brush.horizontalGradient(
                listOf(
                    BlueOceanColors.PelagicSapphire.copy(alpha = alpha),
                    BlueOceanColors.CeruleanGlow.copy(alpha = alpha),
                    BlueOceanColors.StarlightCyan.copy(alpha = alpha)
                )
            ),
            style = Stroke(width = w * 0.115f, cap = StrokeCap.Round)
        )
        drawPath(
            path = underPath,
            brush = Brush.horizontalGradient(
                listOf(
                    BlueOceanColors.CeruleanGlow.copy(alpha = 0.55f * alpha),
                    BlueOceanColors.StarlightCyan.copy(alpha = 0.85f * alpha)
                )
            ),
            style = Stroke(width = w * 0.075f, cap = StrokeCap.Round)
        )
    }
}

/**
 * The BlueOcean blue wave logo (matching the app icon) that animates gracefully
 * with a gentle crest ripple while the AI model is loading, searching, or thinking.
 */
@Composable
fun BlueWaveLogo(
    isActive: Boolean,
    size: Dp = 30.dp,
    modifier: Modifier = Modifier
) {
    val infinite = rememberInfiniteTransition(label = "waveLogo")
    val phase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (isActive) 1350 else 3600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "waveLogoPhase"
    )

    ReactiveBlueWaveGlyph(
        phase = phase,
        amplitudeFraction = if (isActive) 0.085f else 0.025f,
        size = size,
        modifier = modifier
    )
}
