package com.blueocean.ai.ui.shaders

import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import com.blueocean.ai.ui.theme.BlueOceanColors

private const val ALIEN_GALAXY_HORIZON_AGSL = """
uniform float2 uRes;
uniform float uTime;
uniform float2 uParallax;
uniform float uActivity;

half4 main(float2 fragCoord) {
    float2 uv = fragCoord / max(uRes, float2(1.0));
    float2 p = uv + uParallax * 0.035;

    // Deep OLED void base (#02050B)
    half3 col = half3(0.008, 0.020, 0.043);

    // Subtle alien-galaxy indigo & sapphire nebula drift
    float w1 = sin(p.x * 3.1 + uTime * 0.22 + cos(p.y * 2.4 - uTime * 0.15));
    float w2 = cos(p.y * 3.6 - uTime * 0.18 + sin(p.x * 2.7 + uTime * 0.12));
    float nebula = smoothstep(0.15, 1.0, 0.5 + 0.5 * (w1 * 0.55 + w2 * 0.45));
    float upperMask = smoothstep(0.85, 0.05, uv.y);
    col += half3(0.030, 0.055, 0.145) * half(nebula * upperMask * (0.42 + uActivity * 0.22));

    // Soft pelagic blue bottom horizon mist behind the floating ask capsule
    float horizonY = smoothstep(0.72, 1.02, uv.y);
    float horizonWave = 0.85 + 0.15 * sin(uv.x * 5.0 - uTime * (0.6 + uActivity * 1.4));
    float centerFocus = exp(-pow((uv.x - 0.5) * 1.65, 2.0));
    col += half3(0.035, 0.24, 0.42) * half(horizonY * horizonWave * centerFocus * (0.55 + uActivity * 0.35));

    return half4(col, 1.0);
}
"""

@Composable
fun AlienGalaxyBackdrop(
    parallaxX: Float = 0f,
    parallaxY: Float = 0f,
    activityLevel: Float,
    paused: Boolean,
    modifier: Modifier = Modifier,
    parallaxState: androidx.compose.runtime.State<com.blueocean.ai.ui.motion.GyroParallax>? = null
) {
    val timeState = remember { mutableFloatStateOf(0f) }

    LaunchedEffect(paused) {
        if (paused) return@LaunchedEffect
        var lastNs = 0L
        var accSec = timeState.floatValue
        while (true) {
            withFrameNanos { frameNs ->
                if (lastNs == 0L) {
                    lastNs = frameNs
                } else {
                    val deltaNs = frameNs - lastNs
                    if (deltaNs >= 33_333_333L) {
                        accSec += deltaNs / 1_000_000_000f
                        timeState.floatValue = accSec
                        lastNs = frameNs
                    }
                }
            }
        }
    }

    val shader = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { RuntimeShader(ALIEN_GALAXY_HORIZON_AGSL) }.getOrNull()
        } else {
            null
        }
    }

    Canvas(modifier = modifier.fillMaxSize()) {
        val drewShader = if (shader != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val px = parallaxState?.value?.x ?: parallaxX
                val py = parallaxState?.value?.y ?: parallaxY
                shader.setFloatUniform("uRes", size.width.coerceAtLeast(1f), size.height.coerceAtLeast(1f))
                shader.setFloatUniform("uTime", timeState.floatValue)
                shader.setFloatUniform("uParallax", px, py)
                shader.setFloatUniform("uActivity", activityLevel.coerceIn(0f, 1f))
                drawRect(brush = ShaderBrush(shader))
                true
            }.getOrDefault(false)
        } else {
            false
        }

        if (!drewShader) {
            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(
                        BlueOceanColors.AbyssalNavy,
                        BlueOceanColors.VoidBlack,
                        Color(0xFF061B33)
                    )
                )
            )
        }
    }
}
