package com.blueocean.ai.ui.motion

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

data class GyroParallax(val x: Float = 0f, val y: Float = 0f)

/**
 * Low-pass filtered IMU/gyroscope parallax tracker (Sensor.TYPE_ROTATION_VECTOR)
 * giving Unreal Engine 5-style physical depth across UI planes.
 */
@Composable
fun rememberGyroParallax(enabled: Boolean = true): State<GyroParallax> {
    val context = LocalContext.current
    val state = remember { mutableStateOf(GyroParallax()) }

    DisposableEffect(context, enabled) {
        if (!enabled) return@DisposableEffect onDispose {}
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (sm == null || sensor == null) return@DisposableEffect onDispose {}

        val rotMatrix = FloatArray(9)
        val orientation = FloatArray(3)
        var smoothX = 0f
        var smoothY = 0f

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
                SensorManager.getOrientation(rotMatrix, orientation)
                val targetX = (orientation[2] * 1.4f).coerceIn(-1f, 1f)
                val targetY = (orientation[1] * 1.2f).coerceIn(-1f, 1f)
                smoothX += (targetX - smoothX) * 0.10f
                smoothY += (targetY - smoothY) * 0.10f
                state.value = GyroParallax(smoothX, smoothY)
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

        sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
        onDispose { sm.unregisterListener(listener) }
    }
    return state
}

/**
 * UE5-style Z-axis recession when a 3D foreground panel (Settings / Swarm / Citation Peek) opens:
 * smoothly pushes the background canvas into Z-depth with perspective tilt and soft depth blur.
 */
fun Modifier.spatialDepthRecede(
    receded: Boolean,
    gyro: GyroParallax
): Modifier = composed {
    val scale by animateFloatAsState(
        targetValue = if (receded) 0.91f else 1.0f,
        animationSpec = spring(dampingRatio = 0.80f, stiffness = 360f),
        label = "recedeScale"
    )
    val rotY by animateFloatAsState(
        targetValue = if (receded) -8.5f else gyro.x * 1.4f,
        animationSpec = spring(dampingRatio = 0.80f, stiffness = 340f),
        label = "recedeRotY"
    )
    val rotX by animateFloatAsState(
        targetValue = if (receded) 2.5f else -gyro.y * 1.1f,
        animationSpec = spring(dampingRatio = 0.80f, stiffness = 340f),
        label = "recedeRotX"
    )
    val alphaVal by animateFloatAsState(
        targetValue = if (receded) 0.48f else 1.0f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "recedeAlpha"
    )

    this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
            rotationY = rotY
            rotationX = rotX
            alpha = alphaVal
            cameraDistance = 18f * density
        }
        .then(if (receded) Modifier.blur(6.dp) else Modifier)
}

/**
 * Fingertip-tracked 3D tilt for glass source cards & floating panels.
 */
fun Modifier.spatialTiltCard(
    gyro: GyroParallax,
    depthMultiplier: Float = 1.0f,
    onClick: (() -> Unit)? = null
): Modifier = composed {
    var pressTiltX by remember { mutableFloatStateOf(0f) }
    var pressTiltY by remember { mutableFloatStateOf(0f) }

    val animRotX by animateFloatAsState(
        targetValue = pressTiltX - gyro.y * 3.0f * depthMultiplier,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 420f),
        label = "cardRotX"
    )
    val animRotY by animateFloatAsState(
        targetValue = pressTiltY + gyro.x * 3.5f * depthMultiplier,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 420f),
        label = "cardRotY"
    )

    this
        .graphicsLayer {
            rotationX = animRotX
            rotationY = animRotY
            translationX = gyro.x * 6f * depthMultiplier
            translationY = gyro.y * 4f * depthMultiplier
            cameraDistance = 16f * density
        }
        .pointerInput(onClick) {
            detectTapGestures(
                onPress = { offset ->
                    val nx = ((offset.x / size.width.coerceAtLeast(1)) - 0.5f) * 2f
                    val ny = ((offset.y / size.height.coerceAtLeast(1)) - 0.5f) * 2f
                    pressTiltY = nx * 6.5f
                    pressTiltX = -ny * 6.5f
                    tryAwaitRelease()
                    pressTiltX = 0f
                    pressTiltY = 0f
                },
                onTap = { onClick?.invoke() }
            )
        }
}
