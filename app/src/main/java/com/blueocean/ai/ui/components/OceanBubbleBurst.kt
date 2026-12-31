package com.blueocean.ai.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.sin
import kotlin.random.Random

private data class BubbleParticle(
    val xFraction: Float,
    val radiusDp: Float,
    val speedFactor: Float,
    val delayFraction: Float,
    val wobbleAmpDp: Float,
    val wobbleFreq: Float,
    val alphaMax: Float
)

/**
 * Subtle pelagic micro-bubble burst that rises smoothly from bottom to top (~2.2 seconds)
 * and fades out completely. Triggered ONLY on app launch and when starting a New Chat
 * (leaves the existing dark theme completely unchanged).
 */
@Composable
fun OceanBubbleBurst(
    burstKey: Int,
    modifier: Modifier = Modifier
) {
    if (burstKey <= 0) return

    var progress by remember(burstKey) { mutableFloatStateOf(0f) }
    val particles = remember(burstKey) {
        val rng = Random(burstKey * 7919 + 42)
        List(18) {
            BubbleParticle(
                xFraction = 0.06f + rng.nextFloat() * 0.88f,
                radiusDp = 3.5f + rng.nextFloat() * 7.5f,
                speedFactor = 0.85f + rng.nextFloat() * 0.45f,
                delayFraction = rng.nextFloat() * 0.28f,
                wobbleAmpDp = 6f + rng.nextFloat() * 14f,
                wobbleFreq = 3.0f + rng.nextFloat() * 3.5f,
                alphaMax = 0.20f + rng.nextFloat() * 0.26f
            )
        }
    }

    LaunchedEffect(burstKey) {
        progress = 0f
        val durationSec = 2.25f
        var startNs = 0L
        while (progress < 1f) {
            withFrameNanos { now ->
                if (startNs == 0L) startNs = now
                val elapsedSec = (now - startNs) / 1_000_000_000f
                progress = (elapsedSec / durationSec).coerceIn(0f, 1f)
            }
        }
    }

    if (progress >= 1f) return

    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val density = this.density

        for (b in particles) {
            val localT = ((progress - b.delayFraction) / (1f - b.delayFraction)).coerceIn(0f, 1f)
            if (localT <= 0f || localT >= 1f) continue

            val travel = (localT * b.speedFactor).coerceIn(0f, 1.05f)
            val y = h * (1.04f - travel * 1.12f)
            val wobblePx = sin(localT * b.wobbleFreq * Math.PI.toFloat()) * b.wobbleAmpDp * density
            val x = (w * b.xFraction + wobblePx).coerceIn(0f, w)
            val radiusPx = b.radiusDp * density

            // Smooth fade-in at bottom, graceful fade-out near top
            val env = when {
                localT < 0.14f -> localT / 0.14f
                localT > 0.72f -> (1f - localT) / 0.28f
                else -> 1f
            }.coerceIn(0f, 1f)
            val a = b.alphaMax * env

            // Translucent deep-ocean cyan fill + crisp specular rim + tiny highlight dot
            drawCircle(
                color = Color(0xFF38BDF8).copy(alpha = a * 0.30f),
                radius = radiusPx,
                center = Offset(x, y)
            )
            drawCircle(
                color = Color(0xFF7DD3FC).copy(alpha = a),
                radius = radiusPx,
                center = Offset(x, y),
                style = Stroke(width = 1.1f * density)
            )
            drawCircle(
                color = Color.White.copy(alpha = a * 0.85f),
                radius = (radiusPx * 0.24f).coerceAtLeast(1f),
                center = Offset(x - radiusPx * 0.32f, y - radiusPx * 0.32f)
            )
        }
    }
}
