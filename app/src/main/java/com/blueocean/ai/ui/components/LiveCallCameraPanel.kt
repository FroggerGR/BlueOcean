package com.blueocean.ai.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.UseCase
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.blueocean.ai.assistant.DeviceToolsEngine
import com.blueocean.ai.engine.BlueOceanCoreRuntime
import com.blueocean.ai.engine.InferenceOwner
import com.blueocean.ai.ui.theme.BlueOceanColors
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Live CameraX viewfinder embedded inside VoiceCallOverlay so users can show BlueOcean
 * real-world objects, labels, errors, or scenes during a live phone call.
 *
 * Features:
 * - Front / Back camera switch
 * - Pinch-to-zoom + 1x / 2x / 3x quick zoom pills
 * - Rear camera torch / flash toggle
 * - Throttled 100% on-device ML Kit OCR + Vision Labeling (~1.6s cadence + instant Look trigger)
 */
@Composable
fun LiveCallCameraPanel(
    liveVisionSummary: String,
    onVisionContextUpdated: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var useFrontCamera by remember { mutableStateOf(false) }
    var torchEnabled by remember { mutableStateOf(false) }
    var zoomRatio by remember { mutableFloatStateOf(1f) }
    var maxZoomRatio by remember { mutableFloatStateOf(6f) }
    var minZoomRatio by remember { mutableFloatStateOf(1f) }
    var boundCamera by remember { mutableStateOf<Camera?>(null) }

    val previewView = remember {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    val lastAnalyzeMs = remember { AtomicLong(0L) }
    val forceNextFrame = remember { AtomicBoolean(true) }
    val isAnalyzing = remember { AtomicBoolean(false) }
    val isDisposed = remember { AtomicBoolean(false) }
    var cameraProviderRef by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var boundUseCases by remember { mutableStateOf<List<UseCase>>(emptyList()) }

    DisposableEffect(Unit) {
        onDispose {
            isDisposed.set(true)
            DeviceToolsEngine.setLiveCameraTorchController(null)
            DeviceToolsEngine.releaseVisionClients()
            val provider = cameraProviderRef
            val cases = boundUseCases
            if (provider != null && cases.isNotEmpty()) {
                runCatching { provider.unbind(*cases.toTypedArray()) }
            }
            boundUseCases = emptyList()
            boundCamera = null
            analysisExecutor.shutdown()
        }
    }

    var cameraError by remember { mutableStateOf<String?>(null) }
    var isCameraBound by remember { mutableStateOf(false) }

    DisposableEffect(boundCamera) {
        val cam = boundCamera
        if (cam == null) {
            onDispose { }
        } else {
            val observer = androidx.lifecycle.Observer<androidx.camera.core.ZoomState> { zs ->
                minZoomRatio = zs.minZoomRatio.coerceAtLeast(0.5f)
                maxZoomRatio = zs.maxZoomRatio.coerceAtLeast(1f)
            }
            cam.cameraInfo.zoomState.observe(lifecycleOwner, observer)
            onDispose { cam.cameraInfo.zoomState.removeObserver(observer) }
        }
    }

    LaunchedEffect(useFrontCamera) {
        if (useFrontCamera) torchEnabled = false
        zoomRatio = 1f
        cameraError = null
        isCameraBound = false
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            if (isDisposed.get() || analysisExecutor.isShutdown) return@addListener
            runCatching {
                val provider = providerFuture.get()
                cameraProviderRef = provider
                val desiredSelector = if (useFrontCamera) {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                } else {
                    CameraSelector.DEFAULT_BACK_CAMERA
                }
                val selector = when {
                    runCatching { provider.hasCamera(desiredSelector) }.getOrDefault(false) -> desiredSelector
                    runCatching { provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) }.getOrDefault(false) -> CameraSelector.DEFAULT_BACK_CAMERA
                    runCatching { provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) }.getOrDefault(false) -> CameraSelector.DEFAULT_FRONT_CAMERA
                    else -> {
                        cameraError = "No camera hardware available on this device"
                        return@runCatching
                    }
                }
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()
                analysis.setAnalyzer(analysisExecutor) { proxy ->
                    val now = System.currentTimeMillis()
                    val forced = forceNextFrame.getAndSet(false)
                    val llmBusy = BlueOceanCoreRuntime.activeInferenceOwner != InferenceOwner.NONE
                    if (!forced && (llmBusy || now - lastAnalyzeMs.get() < 3000L || isAnalyzing.get())) {
                        proxy.close()
                        return@setAnalyzer
                    }
                    if (!isAnalyzing.compareAndSet(false, true)) {
                        proxy.close()
                        return@setAnalyzer
                    }
                    lastAnalyzeMs.set(now)
                    val bmp = imageProxyToUprightBitmap(proxy)
                    proxy.close()
                    if (bmp == null) {
                        isAnalyzing.set(false)
                        return@setAnalyzer
                    }
                    scope.launch {
                        try {
                            val summary = DeviceToolsEngine.analyzeBitmapLive(bmp)
                            if (summary.isNotBlank()) {
                                onVisionContextUpdated(summary)
                            }
                        } finally {
                            if (!bmp.isRecycled) bmp.recycle()
                            isAnalyzing.set(false)
                        }
                    }
                }
                if (boundUseCases.isNotEmpty()) {
                    runCatching { provider.unbind(*boundUseCases.toTypedArray()) }
                } else {
                    runCatching { provider.unbindAll() }
                }
                val cam = provider.bindToLifecycle(lifecycleOwner, selector, preview, analysis)
                boundUseCases = listOf(preview, analysis)
                boundCamera = cam
                isCameraBound = true
                cam.cameraInfo.zoomState.value?.let { zs ->
                    minZoomRatio = zs.minZoomRatio.coerceAtLeast(0.5f)
                    maxZoomRatio = zs.maxZoomRatio.coerceAtLeast(1f)
                }
                cam.cameraControl.setZoomRatio(1f.coerceIn(minZoomRatio, maxZoomRatio))
            }.onFailure { err ->
                Log.w("LiveCallCameraPanel", "CameraX bind failed: ${err.message}")
                cameraError = err.message ?: "Unable to start camera preview"
            }
        }, ContextCompat.getMainExecutor(context))
    }

    LaunchedEffect(torchEnabled, boundCamera, useFrontCamera) {
        val cam = boundCamera ?: return@LaunchedEffect
        if (cam.cameraInfo.hasFlashUnit() && !useFrontCamera) {
            DeviceToolsEngine.setLiveCameraTorchController { desiredOn ->
                torchEnabled = desiredOn
                runCatching { cam.cameraControl.enableTorch(desiredOn); true }.getOrDefault(false)
            }
            runCatching { cam.cameraControl.enableTorch(torchEnabled) }
        } else {
            DeviceToolsEngine.setLiveCameraTorchController(null)
        }
    }

    val shape = RoundedCornerShape(26.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Color(0xFF040A16))
            .border(1.dp, BlueOceanColors.SpecularCyanRim.copy(alpha = 0.55f), shape)
            .pointerInput(boundCamera, minZoomRatio, maxZoomRatio) {
                detectTransformGestures { _, _, zoomChange, _ ->
                    if (zoomChange != 1f) {
                        val next = (zoomRatio * zoomChange).coerceIn(minZoomRatio, maxZoomRatio)
                        zoomRatio = next
                        boundCamera?.cameraControl?.setZoomRatio(next)
                    }
                }
            }
            .pointerInput(boundCamera) {
                detectTapGestures { offset ->
                    val cam = boundCamera ?: return@detectTapGestures
                    runCatching {
                        val pt = previewView.meteringPointFactory.createPoint(offset.x, offset.y)
                        val action = FocusMeteringAction.Builder(pt).build()
                        cam.cameraControl.startFocusAndMetering(action)
                    }
                }
            }
    ) {
        AndroidView(
            factory = { previewView },
            modifier = Modifier.fillMaxSize()
        )

        if (cameraError != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xCC030712))
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = cameraError ?: "Camera unavailable",
                    color = Color(0xFFFCA5A5),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        // Top-left minimal OpenAI-style live status pill (no probability percentages)
        Row(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(12.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xAA040D1E))
                .border(1.dp, Color(0x3838BDF8), RoundedCornerShape(16.dp))
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(
                        when {
                            cameraError != null -> Color(0xFFEF4444)
                            isCameraBound -> Color(0xFF22D3EE)
                            else -> Color(0xFFFBBF24)
                        }
                    )
            )
            Text(
                text = when {
                    cameraError != null -> "Camera offline"
                    !isCameraBound -> "Starting camera…"
                    else -> "Live"
                },
                color = BlueOceanColors.TextPrimary,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        // Top-right camera controls: Torch + Scan Now + Flip Front/Back
        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (!useFrontCamera && boundCamera?.cameraInfo?.hasFlashUnit() == true) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(if (torchEnabled) Color(0xCC0EA5E9) else Color(0xAA040D1E))
                        .clickable { torchEnabled = !torchEnabled },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (torchEnabled) Icons.Rounded.FlashOn else Icons.Rounded.FlashOff,
                        contentDescription = if (torchEnabled) "Turn off flashlight" else "Turn on flashlight",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(Color(0xAA040D1E))
                    .clickable { forceNextFrame.set(true) },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.CenterFocusStrong,
                    contentDescription = "Scan frame now",
                    tint = BlueOceanColors.StarlightCyan,
                    modifier = Modifier.size(18.dp)
                )
            }
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(Color(0xAA040D1E))
                    .clickable { useFrontCamera = !useFrontCamera },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Cameraswitch,
                    contentDescription = "Switch front and back camera",
                    tint = Color.White,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        // Clean frosted zoom pills at bottom-center (cluttered percentages removed)
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 12.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0x88040D1E))
                .padding(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            listOf(1f, 2f, 3f).filter { it <= maxZoomRatio + 0.1f }.forEach { preset ->
                val active = kotlin.math.abs(zoomRatio - preset) < 0.35f
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (active) Color(0xCC0EA5E9) else Color.Transparent)
                        .clickable {
                            val target = preset.coerceIn(minZoomRatio, maxZoomRatio)
                            zoomRatio = target
                            boundCamera?.cameraControl?.setZoomRatio(target)
                        }
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = "${preset.toInt()}x",
                        color = Color.White,
                        fontSize = 11.5.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                    )
                }
            }
        }
    }
}

private fun imageProxyToUprightBitmap(proxy: ImageProxy): Bitmap? {
    return runCatching {
        val raw = proxy.toBitmap()
        val rot = proxy.imageInfo.rotationDegrees
        val maxDim = 768f
        val scale = minOf(1f, maxDim / maxOf(raw.width, raw.height).coerceAtLeast(1))
        val m = Matrix().apply {
            if (rot != 0) postRotate(rot.toFloat())
            if (scale < 1f) postScale(scale, scale)
        }
        val transformed = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
        if (transformed !== raw && !raw.isRecycled) raw.recycle()
        transformed
    }.getOrNull()
}
