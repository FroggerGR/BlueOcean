package com.blueocean.ai.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.blueocean.ai.agent.SwarmWorkerState
import com.blueocean.ai.engine.CanvasPayload
import com.blueocean.ai.engine.GeneratedArtifact
import com.blueocean.ai.search.WebPhoto
import com.blueocean.ai.search.WebSource
import com.blueocean.ai.ui.ActiveProjectState
import com.blueocean.ai.ui.motion.GyroParallax
import com.blueocean.ai.ui.theme.BlueOceanColors
import com.blueocean.ai.voice.VoiceUiState
import kotlin.math.sin

/**
 * Full-screen hands-free Live Voice Call overlay:
 * - Centered, borderless animated BlueOcean app-icon wave (ReactiveBlueWaveGlyph) — NO tap-to-talk
 * - Always listening automatically; just talk to ask or interrupt
 * - Top-left minimize chevron & swipe-down shrinks call into MiniVoiceCallBar so you can browse chats
 * - Voice-summoned Live Workspace Preview sheet for active projects, artifacts, and live event photos
 */
@Composable
fun VoiceCallOverlay(
    voiceState: VoiceUiState,
    isGenerating: Boolean,
    lastUserText: String,
    lastAssistantText: String,
    activeProject: ActiveProjectState? = null,
    showWorkspacePreview: Boolean = false,
    previewPhotos: List<WebPhoto> = emptyList(),
    previewSources: List<WebSource> = emptyList(),
    gyroState: androidx.compose.runtime.State<GyroParallax> = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(GyroParallax()) },
    savedArtifactPaths: Set<String> = emptySet(),
    onMinimizeCall: () -> Unit = {},
    isCameraEnabled: Boolean = false,
    liveCameraVisionSummary: String = "",
    onToggleCamera: () -> Unit = {},
    onCameraVisionUpdated: (String) -> Unit = {},
    onToggleMute: () -> Unit,
    onEndCall: () -> Unit,
    onDismissPreview: () -> Unit = {},
    onTapPhoto: (WebPhoto) -> Unit = {},
    onSelectSource: (WebSource) -> Unit = {},
    onSaveArtifact: (GeneratedArtifact) -> Unit = {},
    onOpenArtifact: (GeneratedArtifact) -> Unit = {},
    swarmWorkers: List<SwarmWorkerState> = emptyList(),
    previewCanvas: CanvasPayload? = null,
    onExportCanvas: (CanvasPayload) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val liveStatus = when {
        voiceState.isSpeaking && voiceState.isMuted -> "Speaking · Mic muted"
        voiceState.isSpeaking -> "Speaking"
        isGenerating && voiceState.isMuted -> "Thinking… · Mic muted"
        isGenerating -> "Thinking…"
        voiceState.isMuted -> "Mic muted"
        voiceState.isListening -> "Listening…"
        else -> voiceState.statusText.ifBlank { "Listening…" }
    }

    var dragSum by remember { mutableFloatStateOf(0f) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color(0xFA020714),
                        Color(0xFA06142B),
                        Color(0xFA020714)
                    )
                )
            )
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 20.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Top header with subtle minimize chevron + centered live status (supports swipe-down to shrink)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .pointerInput(Unit) {
                    detectVerticalDragGestures(
                        onDragEnd = {
                            if (dragSum > 110f) onMinimizeCall()
                            dragSum = 0f
                        },
                        onDragCancel = { dragSum = 0f },
                        onVerticalDrag = { _, dragAmount ->
                            if (dragAmount > 0f) dragSum += dragAmount
                        }
                    )
                }
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(Color(0x440C1E3A))
                    .clickable { onMinimizeCall() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = "Shrink call",
                    tint = BlueOceanColors.TextPrimary.copy(alpha = 0.9f),
                    modifier = Modifier.size(22.dp)
                )
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.align(Alignment.Center)
            ) {
                Text(
                    text = "BlueOcean Live",
                    color = BlueOceanColors.TextPrimary,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.2.sp
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = liveStatus,
                    color = BlueOceanColors.StarlightCyan,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
                if (activeProject != null && (activeProject.isRunning || activeProject.isPaused) && !showWorkspacePreview) {
                    Spacer(Modifier.height(4.dp))
                    val projLabel = buildString {
                        append(activeProject.phase.label)
                        if (activeProject.maxCycles > 0) {
                            append(" · ${activeProject.currentCycle}/${activeProject.maxCycles}")
                        }
                    }
                    Text(
                        text = "$projLabel · ${activeProject.statusText}",
                        color = BlueOceanColors.StarlightCyan.copy(alpha = 0.8f),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Weighted center stage: never overlaps header, workspace preview, or bottom call dock
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(vertical = 12.dp)
                .pointerInput(Unit) {
                    detectVerticalDragGestures(
                        onDragEnd = {
                            if (dragSum > 130f) onMinimizeCall()
                            dragSum = 0f
                        },
                        onDragCancel = { dragSum = 0f },
                        onVerticalDrag = { _, dragAmount ->
                            if (dragAmount > 0f) dragSum += dragAmount
                        }
                    )
                },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            if (isCameraEnabled) {
                LiveCallCameraPanel(
                    liveVisionSummary = liveCameraVisionSummary,
                    onVisionContextUpdated = onCameraVisionUpdated,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .heightIn(min = 210.dp, max = if (showWorkspacePreview) 260.dp else 400.dp)
                )
            } else {
                AppIconVoiceWave(
                    voiceState = voiceState,
                    isGenerating = isGenerating,
                    modifier = Modifier.size(if (showWorkspacePreview) 132.dp else 186.dp)
                )
            }

            if (!showWorkspacePreview) {
                Spacer(Modifier.height(18.dp))
                val caption = when {
                    voiceState.partialTranscript.isNotBlank() -> voiceState.partialTranscript
                    voiceState.isSpeaking && lastAssistantText.isNotBlank() -> lastAssistantText
                    lastUserText.isNotBlank() && isGenerating -> lastUserText
                    lastAssistantText.isNotBlank() -> lastAssistantText
                    else -> if (isCameraEnabled) "Point your camera and ask anything." else "Start speaking — I'm listening."
                }
                Text(
                    text = caption,
                    color = BlueOceanColors.TextPrimary.copy(alpha = 0.88f),
                    fontSize = 14.5.sp,
                    lineHeight = 21.sp,
                    textAlign = TextAlign.Center,
                    maxLines = if (isCameraEnabled) 2 else 4,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 12.dp)
                )
            }
        }

        // Voice-summoned Live Workspace / Event Photo Preview Sheet
        val resolvedPhotos = if (previewPhotos.isNotEmpty()) {
            previewPhotos
        } else {
            activeProject?.latestPhotos?.takeIf { it.isNotEmpty() }
                ?: listOfNotNull(activeProject?.latestHeroPhoto)
        }
        val hasPreviewContent = activeProject != null || resolvedPhotos.isNotEmpty() ||
            previewSources.isNotEmpty() || swarmWorkers.isNotEmpty() || previewCanvas != null
        AnimatedVisibility(
            visible = showWorkspacePreview && hasPreviewContent,
            enter = fadeIn() + slideInVertically(initialOffsetY = { it / 2 }),
            exit = fadeOut() + slideOutVertically(targetOffsetY = { it / 2 }),
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp)
        ) {
            LiveWorkspacePreviewSheet(
                activeProject = activeProject,
                previewPhotos = resolvedPhotos,
                previewSources = previewSources,
                swarmWorkers = swarmWorkers,
                previewCanvas = previewCanvas,
                onExportCanvas = onExportCanvas,
                gyroState = gyroState,
                savedArtifactPaths = savedArtifactPaths,
                onDismiss = onDismissPreview,
                onTapPhoto = onTapPhoto,
                onSelectSource = onSelectSource,
                onSaveArtifact = onSaveArtifact,
                onOpenArtifact = onOpenArtifact
            )
        }

        // Bottom controls: Live Camera + Mic-Only Mute + End Call
        Row(
            modifier = Modifier.padding(bottom = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(28.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(if (isCameraEnabled) Color(0x550EA5E9) else Color(0x880C1E3A))
                        .border(
                            1.dp,
                            if (isCameraEnabled) Color(0xFF38BDF8) else BlueOceanColors.SpecularCyanRim,
                            CircleShape
                        )
                        .clickable { onToggleCamera() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isCameraEnabled) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff,
                        contentDescription = if (isCameraEnabled) "Turn camera off" else "Turn camera on",
                        tint = if (isCameraEnabled) BlueOceanColors.StarlightCyan else BlueOceanColors.TextPrimary,
                        modifier = Modifier.size(24.dp)
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (isCameraEnabled) "Cam On" else "Video",
                    color = BlueOceanColors.TextMuted,
                    fontSize = 11.5.sp
                )
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(if (voiceState.isMuted) Color(0x55EF4444) else Color(0x880C1E3A))
                        .border(
                            1.dp,
                            if (voiceState.isMuted) Color(0xFFEF4444) else BlueOceanColors.SpecularCyanRim,
                            CircleShape
                        )
                        .clickable { onToggleMute() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (voiceState.isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                        contentDescription = if (voiceState.isMuted) "Unmute" else "Mute",
                        tint = if (voiceState.isMuted) Color(0xFFFCA5A5) else BlueOceanColors.TextPrimary,
                        modifier = Modifier.size(24.dp)
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (voiceState.isMuted) "Muted" else "Mute",
                    color = BlueOceanColors.TextMuted,
                    fontSize = 11.5.sp
                )
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(Color(0xFFDC2626))
                        .clickable { onEndCall() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CallEnd,
                        contentDescription = "End Call",
                        tint = Color.White,
                        modifier = Modifier.size(28.dp)
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "End",
                    color = BlueOceanColors.TextMuted,
                    fontSize = 11.5.sp
                )
            }
        }
    }
}

/**
 * Compact floating Pelagic Mini-Call Bar shown above AskBarCapsule when the user shrinks
 * an active live voice call to browse chats, photos, sources, or threads.
 */
@Composable
fun MiniVoiceCallBar(
    voiceState: VoiceUiState,
    isGenerating: Boolean,
    onExpand: () -> Unit,
    onToggleMute: () -> Unit,
    onEndCall: () -> Unit,
    modifier: Modifier = Modifier
) {
    val pillShape = RoundedCornerShape(24.dp)
    val statusLabel = when {
        voiceState.isSpeaking && voiceState.isMuted -> "Speaking · Mic muted"
        voiceState.isSpeaking -> "Speaking…"
        isGenerating -> "Thinking…"
        voiceState.isMuted -> "Mic muted"
        voiceState.isListening -> "Listening…"
        else -> "Live Call"
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .clip(pillShape)
            .background(Color(0xEE08162E))
            .border(1.dp, BlueOceanColors.SpecularCyanRim.copy(alpha = 0.65f), pillShape)
            .clickable { onExpand() }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            BlueWaveLogo(
                isActive = !voiceState.isMuted && (voiceState.isSpeaking || voiceState.isListening || isGenerating),
                size = 24.dp
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "BlueOcean Live",
                    color = BlueOceanColors.TextPrimary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (voiceState.partialTranscript.isNotBlank()) voiceState.partialTranscript else statusLabel,
                    color = BlueOceanColors.StarlightCyan,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(if (voiceState.isMuted) Color(0x55EF4444) else Color(0x880C1E3A))
                    .clickable { onToggleMute() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (voiceState.isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                    contentDescription = if (voiceState.isMuted) "Unmute" else "Mute",
                    tint = if (voiceState.isMuted) Color(0xFFFCA5A5) else BlueOceanColors.TextPrimary,
                    modifier = Modifier.size(18.dp)
                )
            }
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(Color(0xFFDC2626))
                    .clickable { onEndCall() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.CallEnd,
                    contentDescription = "End Call",
                    tint = Color.White,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

/**
 * Centered, borderless BlueOcean app-icon wave animation driven smoothly by mic RMS,
 * speaking cadence, and thinking state — zero borders, zero background, zero clickable handler.
 */
@Composable
private fun AppIconVoiceWave(
    voiceState: VoiceUiState,
    isGenerating: Boolean,
    modifier: Modifier = Modifier
) {
    var timeSec by remember { mutableFloatStateOf(0f) }
    var smoothAmp by remember { mutableFloatStateOf(0.03f) }
    var smoothSpeed by remember { mutableFloatStateOf(1.6f) }
    var smoothScale by remember { mutableFloatStateOf(1.0f) }

    val targetAmp = when {
        voiceState.isMuted -> 0.018f
        voiceState.isSpeaking -> 0.088f
        voiceState.isListening -> 0.032f + voiceState.rmsNormalized.coerceIn(0f, 1f) * 0.098f
        isGenerating -> 0.056f
        else -> 0.026f
    }
    val targetSpeed = when {
        voiceState.isMuted -> 0.85f
        voiceState.isSpeaking -> 3.9f
        voiceState.isListening -> 2.1f + voiceState.rmsNormalized.coerceIn(0f, 1f) * 2.4f
        isGenerating -> 2.8f
        else -> 1.4f
    }
    val targetScale = when {
        voiceState.isMuted -> 0.94f
        voiceState.isSpeaking -> 1.05f
        voiceState.isListening -> 1.0f + voiceState.rmsNormalized.coerceIn(0f, 1f) * 0.06f
        isGenerating -> 1.015f
        else -> 0.98f
    }

    val liveTargetAmp by rememberUpdatedState(targetAmp)
    val liveTargetSpeed by rememberUpdatedState(targetSpeed)
    val liveTargetScale by rememberUpdatedState(targetScale)

    LaunchedEffect(Unit) {
        var lastNanos = 0L
        while (true) {
            withFrameNanos { now ->
                if (lastNanos != 0L) {
                    val dt = ((now - lastNanos) / 1_000_000_000f).coerceIn(0f, 0.05f)
                    val blend = (dt * 60f).coerceIn(0.25f, 2.5f)
                    smoothAmp += (liveTargetAmp - smoothAmp) * (0.16f * blend).coerceAtMost(1f)
                    smoothSpeed += (liveTargetSpeed - smoothSpeed) * (0.10f * blend).coerceAtMost(1f)
                    smoothScale += (liveTargetScale - smoothScale) * (0.12f * blend).coerceAtMost(1f)
                    timeSec += dt * smoothSpeed
                }
                lastNanos = now
            }
        }
    }

    val dynamicAmp = if (voiceState.isSpeaking) {
        (smoothAmp * (0.72f + 0.28f * sin(timeSec * 3.1f))).coerceIn(0.02f, 0.14f)
    } else if (isGenerating) {
        (smoothAmp + 0.016f * sin(timeSec * 2.0f)).coerceIn(0.02f, 0.14f)
    } else {
        smoothAmp
    }

    val dynamicScale = if (voiceState.isSpeaking) {
        smoothScale + 0.025f * sin(timeSec * 2.4f)
    } else {
        smoothScale
    }

    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        ReactiveBlueWaveGlyph(
            phase = timeSec,
            amplitudeFraction = dynamicAmp,
            size = 172.dp,
            alpha = if (voiceState.isMuted) 0.45f else 1f,
            modifier = Modifier.graphicsLayer {
                scaleX = dynamicScale
                scaleY = dynamicScale
            }
        )
    }
}

@Composable
private fun LiveWorkspacePreviewSheet(
    activeProject: ActiveProjectState?,
    previewPhotos: List<WebPhoto>,
    previewSources: List<WebSource>,
    swarmWorkers: List<SwarmWorkerState> = emptyList(),
    previewCanvas: CanvasPayload? = null,
    onExportCanvas: (CanvasPayload) -> Unit = {},
    gyroState: androidx.compose.runtime.State<GyroParallax>,
    savedArtifactPaths: Set<String>,
    onDismiss: () -> Unit,
    onTapPhoto: (WebPhoto) -> Unit,
    onSelectSource: (WebSource) -> Unit,
    onSaveArtifact: (GeneratedArtifact) -> Unit,
    onOpenArtifact: (GeneratedArtifact) -> Unit
) {
    val shape = RoundedCornerShape(22.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 150.dp, max = 250.dp)
            .clip(shape)
            .background(Color(0xEE08162E))
            .border(1.dp, BlueOceanColors.SpecularCyanRim.copy(alpha = 0.65f), shape)
            .padding(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                val sheetTitle = activeProject?.latestPreviewTitle?.takeIf { it.isNotBlank() }
                    ?: activeProject?.objective?.takeIf { it.isNotBlank() }
                    ?: previewPhotos.firstOrNull()?.caption?.takeIf { it.isNotBlank() }
                    ?: previewSources.firstOrNull()?.title?.takeIf { it.isNotBlank() }
                    ?: "Live Preview"
                Text(
                    text = sheetTitle,
                    color = BlueOceanColors.TextPrimary,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (activeProject != null) {
                    val cycleLabel = if (activeProject.maxCycles > 0) {
                        "Cycle ${activeProject.currentCycle}/${activeProject.maxCycles} · ${activeProject.statusText}"
                    } else activeProject.statusText
                    Text(
                        text = cycleLabel,
                        color = BlueOceanColors.StarlightCyan,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                } else if (previewPhotos.isNotEmpty() || previewSources.isNotEmpty()) {
                    val subtitle = buildList {
                        if (previewPhotos.isNotEmpty()) add(if (previewPhotos.size == 1) "1 Photo" else "${previewPhotos.size} Photos")
                        if (previewSources.isNotEmpty()) add(if (previewSources.size == 1) "1 Article" else "${previewSources.size} Articles")
                    }.joinToString(" · ")
                    Text(
                        text = subtitle,
                        color = BlueOceanColors.StarlightCyan,
                        fontSize = 11.sp
                    )
                }
            }
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(Color(0x550C1E3A))
                    .clickable { onDismiss() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "Hide preview",
                    tint = BlueOceanColors.TextMuted,
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        if (activeProject != null && activeProject.steeringDirectives.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Queued edits: ${activeProject.steeringDirectives.joinToString(" • ")}",
                color = BlueOceanColors.StarlightCyan.copy(alpha = 0.85f),
                fontSize = 11.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }

        Spacer(Modifier.height(10.dp))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (swarmWorkers.isNotEmpty()) {
                SwarmWorkerStrip(workers = swarmWorkers)
            }
            if (previewCanvas != null) {
                CanvasPreviewCard(
                    payload = previewCanvas,
                    onExportHtml = onExportCanvas,
                    previewHeight = 200.dp
                )
            }
            if (previewPhotos.isNotEmpty()) {
                OnlinePhotoGallery(
                    photos = previewPhotos,
                    gyroState = gyroState,
                    onTapPhoto = onTapPhoto
                )
            }

            if (previewSources.isNotEmpty()) {
                SourceCardStrip(
                    sources = previewSources,
                    gyroState = gyroState,
                    onSelectSource = onSelectSource
                )
            }

            if (activeProject != null && activeProject.latestPreviewText.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xCC040B18))
                        .border(1.dp, Color(0x3338BDF8), RoundedCornerShape(12.dp))
                        .padding(10.dp)
                        .horizontalScroll(rememberScrollState())
                ) {
                    Text(
                        text = activeProject.latestPreviewText,
                        color = BlueOceanColors.TextPrimary.copy(alpha = 0.92f),
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }

            if (activeProject != null && activeProject.latestArtifacts.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    activeProject.latestArtifacts.forEach { artifact ->
                        val isSaved = artifact.relativePath in savedArtifactPaths
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0x990C1E3A))
                                .border(1.dp, BlueOceanColors.SpecularCyanRim.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                                .clickable { if (isSaved) onOpenArtifact(artifact) else onSaveArtifact(artifact) }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = artifact.fileName,
                                color = BlueOceanColors.TextPrimary,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = if (isSaved) "Open" else "Save",
                                color = BlueOceanColors.StarlightCyan,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }
    }
}
