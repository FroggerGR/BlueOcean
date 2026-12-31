package com.blueocean.ai.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.app.Activity
import android.app.role.RoleManager
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import java.io.File
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.AddComment
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.blueocean.ai.assistant.ScreenInteractionBridge
import com.blueocean.ai.engine.GeneratedArtifact
import com.blueocean.ai.engine.SessionMode
import com.blueocean.ai.update.UpdatePhase
import com.blueocean.ai.search.WebSource
import com.blueocean.ai.engine.InlineWidgetEngine
import com.blueocean.ai.ui.components.AskBarCapsule
import com.blueocean.ai.ui.components.InlineWidgetCard
import com.blueocean.ai.ui.components.BlueWaveLogo
import com.blueocean.ai.ui.components.CitationPrismPeek
import com.blueocean.ai.ui.components.MiniVoiceCallBar
import com.blueocean.ai.ui.components.CanvasPreviewCard
import com.blueocean.ai.ui.components.OnlinePhotoGallery
import com.blueocean.ai.ui.components.RichMarkdownAnswer
import com.blueocean.ai.ui.components.SwarmWorkerStrip
import com.blueocean.ai.ui.components.OnlinePhotoLightbox
import com.blueocean.ai.ui.components.SourceCardStrip
import com.blueocean.ai.ui.components.ImportMemoriesModal
import com.blueocean.ai.ui.components.SpatialControlPanel
import com.blueocean.ai.ui.components.OceanBubbleBurst
import com.blueocean.ai.ui.components.VoiceCallOverlay
import com.blueocean.ai.ui.motion.rememberGyroParallax
import com.blueocean.ai.ui.motion.spatialDepthRecede
import com.blueocean.ai.ui.shaders.AlienGalaxyBackdrop
import com.blueocean.ai.ui.theme.BlueOceanColors

private enum class PendingAudioAction { NONE, MIC_DICTATION, VOICE_CALL }

@Composable
fun BlueOceanScreen(viewModel: BlueOceanViewModel) {
    val context = LocalContext.current
    val state by viewModel.uiState.collectAsState()
    val voiceState by viewModel.voiceState.collectAsState()
    val updateState by viewModel.updateState.collectAsState()
    val gyro by rememberGyroParallax(enabled = !state.thermalBand.pauseAmbientShader)
    val listState = rememberLazyListState()
    val isOverlayOpen = state.showControlPanel || state.showImportMemoriesSheet || state.peekedSource != null || state.peekedPhoto != null || (voiceState.isVoiceCallActive && !state.isVoiceCallMinimized)
    val isBusy = state.isInitializingModel || state.isGenerating || (state.activeProject?.isRunning == true)

    var pendingAudioAction by remember { mutableStateOf(PendingAudioAction.NONE) }
    var showAttachMenu by remember { mutableStateOf(false) }
    var pendingCameraUri by remember { mutableStateOf<Uri?>(null) }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            viewModel.attachImageUri(uri)
        }
    }

    val cameraCaptureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { ok ->
        val uri = pendingCameraUri
        if (ok && uri != null) {
            viewModel.attachImageUri(uri)
        }
        pendingCameraUri = null
    }

    val cameraPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            runCatching {
                val dir = File(context.cacheDir, "camera").apply { mkdirs() }
                val photoFile = File(dir, "capture_${System.currentTimeMillis()}.jpg")
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", photoFile)
                pendingCameraUri = uri
                cameraCaptureLauncher.launch(uri)
            }.onFailure {
                viewModel.showTransientNotice("Could not launch camera: ${it.message}")
            }
        } else {
            viewModel.showTransientNotice("Camera permission is required to take a photo.")
        }
    }

    val vaultDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.ingestVaultDocument(uri)
        }
    }

    // Route hardware volume keys to Call volume while in Live Voice Call (USAGE_VOICE_COMMUNICATION)
    DisposableEffect(voiceState.isVoiceCallActive) {
        val act = context as? Activity
        if (voiceState.isVoiceCallActive) {
            act?.volumeControlStream = AudioManager.STREAM_VOICE_CALL
        } else {
            act?.volumeControlStream = AudioManager.USE_DEFAULT_STREAM_TYPE
        }
        onDispose {
            act?.volumeControlStream = AudioManager.USE_DEFAULT_STREAM_TYPE
        }
    }

    var isDefaultAssistantHeld by remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
            } else false
        )
    }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                isDefaultAssistantHeld = context.getSystemService(RoleManager::class.java)
                    ?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val audioPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            when (pendingAudioAction) {
                PendingAudioAction.MIC_DICTATION -> viewModel.toggleMicDictation()
                PendingAudioAction.VOICE_CALL -> viewModel.startVoiceCall()
                PendingAudioAction.NONE -> Unit
            }
        } else {
            viewModel.showTransientNotice("Microphone permission is required for voice. Enable it in App Settings.")
        }
        pendingAudioAction = PendingAudioAction.NONE
    }

    val ggufPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importLocalGguf(uri)
        }
    }

    val installPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.resumePendingUpdateInstall()
    }

    val devicePermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val anyGranted = results.values.any { it }
        if (anyGranted) {
            viewModel.showTransientNotice("Permission granted — ask again to read your device data.")
        } else {
            viewModel.showTransientNotice("Permission denied. You can enable it anytime in App Settings.")
        }
        viewModel.clearPendingPermission()
    }

    val callCameraPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            viewModel.setVoiceCallCameraEnabled(true)
        } else {
            viewModel.showTransientNotice("Camera permission is required for live call vision.")
        }
    }

    LaunchedEffect(state.pendingPermissionRequest) {
        val req = state.pendingPermissionRequest ?: return@LaunchedEffect
        val perms = when (req) {
            "photos", Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_EXTERNAL_STORAGE -> buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.READ_MEDIA_IMAGES)
                } else {
                    add(Manifest.permission.READ_EXTERNAL_STORAGE)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    add(Manifest.permission.ACCESS_MEDIA_LOCATION)
                }
            }.toTypedArray()
            "calendar", Manifest.permission.READ_CALENDAR -> arrayOf(Manifest.permission.READ_CALENDAR)
            "contacts", Manifest.permission.READ_CONTACTS -> arrayOf(Manifest.permission.READ_CONTACTS)
            Manifest.permission.CALL_PHONE -> arrayOf(Manifest.permission.CALL_PHONE)
            else -> emptyArray()
        }
        if (perms.isNotEmpty()) {
            devicePermLauncher.launch(perms)
        } else {
            viewModel.clearPendingPermission()
        }
    }

    val roleRequestLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        val held = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true
        } else false
        isDefaultAssistantHeld = held
        if (!held) {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }

    val lastAnswerLen = state.entries.lastOrNull()?.answer?.length ?: 0
    val isLastStreaming = state.entries.lastOrNull()?.isStreaming == true
    LaunchedEffect(state.entries.size, lastAnswerLen) {
        if (state.entries.isNotEmpty()) {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            val nearBottom = lastVisible >= (state.entries.lastIndex - 1).coerceAtLeast(0)
            if (nearBottom || !isLastStreaming) {
                listState.scrollToItem(state.entries.lastIndex, scrollOffset = 99_999)
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(BlueOceanColors.VoidBlack)) {
        // Plane 0: AGSL Alien Galaxy Nebula + Pelagic Bottom Horizon Glow
        AlienGalaxyBackdrop(
            parallaxX = gyro.x,
            parallaxY = gyro.y,
            activityLevel = if (isBusy || voiceState.isListening || voiceState.isSpeaking) 1.0f else 0.15f,
            paused = state.thermalBand.pauseAmbientShader
        )

        // Plane 1: True Full-Screen Reading Canvas (cutout-safe, edge-to-edge)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .spatialDepthRecede(receded = isOverlayOpen, gyro = gyro)
                .displayCutoutPadding()
                .navigationBarsPadding()
                .imePadding()
        ) {
            // Minimal Header: animated Blue Wave logo on left + New Chat button on top right
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clickable { viewModel.setShowControlPanel(true) }
                ) {
                    BlueWaveLogo(isActive = isBusy, size = 30.dp)
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(
                            text = "BlueOcean",
                            color = BlueOceanColors.TextPrimary,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = (-0.2).sp
                        )
                        Text(
                            text = if (state.isInitializingModel) {
                                state.initStatusText
                            } else {
                                "${state.thinkingLevel.label} · AUTO"
                            },
                            color = BlueOceanColors.TextMuted,
                            fontSize = 11.sp
                        )
                    }
                }

                // Top-right New Chat button
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xAA0C1E3A))
                        .border(1.dp, BlueOceanColors.SpecularCyanRim.copy(alpha = 0.55f), RoundedCornerShape(16.dp))
                        .clickable { viewModel.startNewThread() }
                        .padding(horizontal = 11.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AddComment,
                        contentDescription = "New Chat",
                        tint = BlueOceanColors.StarlightCyan,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = "New",
                        color = BlueOceanColors.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // Private GitHub Launch Auto-Updater live status banner
            AnimatedVisibility(visible = updateState.isActiveBanner) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xDD0B1F42))
                        .border(1.dp, BlueOceanColors.CeruleanGlow.copy(alpha = 0.7f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = updateState.statusText,
                            color = BlueOceanColors.StarlightCyan,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f)
                        )
                        if (updateState.phase == UpdatePhase.NEEDS_INSTALL_PERMISSION) {
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Allow",
                                color = Color.White,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(BlueOceanColors.CeruleanGlow)
                                    .clickable {
                                        val intent = Intent(
                                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                            Uri.parse("package:${context.packageName}")
                                        )
                                        installPermLauncher.launch(intent)
                                    }
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        } else if (updateState.phase == UpdatePhase.RESTART_READY) {
                            Spacer(Modifier.width(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = "Restart Now",
                                    color = Color.White,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(BlueOceanColors.CeruleanGlow)
                                        .clickable { viewModel.restartAppAfterUpdate() }
                                        .padding(horizontal = 10.dp, vertical = 5.dp)
                                )
                                Text(
                                    text = "Dismiss",
                                    color = BlueOceanColors.TextSecondary,
                                    fontSize = 11.5.sp,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Color(0x3364748B))
                                        .clickable { viewModel.dismissUpdateBanner() }
                                        .padding(horizontal = 8.dp, vertical = 5.dp)
                                )
                            }
                        }
                    }
                    if (updateState.phase == UpdatePhase.DOWNLOADING || updateState.phase == UpdatePhase.INSTALLING) {
                        LinearProgressIndicator(
                            progress = { updateState.progress.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)),
                            color = BlueOceanColors.CeruleanGlow,
                            trackColor = Color(0x331D4ED8)
                        )
                    }
                }
            }

            // Main Conversation Feed
            if (state.entries.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 28.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        BlueWaveLogo(isActive = isBusy, size = 56.dp)
                        Spacer(Modifier.height(16.dp))
                        Text(
                            text = "Deep local intelligence.",
                            style = MaterialTheme.typography.headlineSmall,
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = if (state.isInitializingModel) {
                                state.initStatusText
                            } else if (state.sessionMode == SessionMode.TASK) {
                                "Task mode active. Build files, code, or run an overnight Gauntlet audit loop."
                            } else {
                                "Private local AI on ${state.hardwareProfile.generation.marketingName}. Ask by text, voice, or live call."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = BlueOceanColors.TextSecondary,
                            textAlign = TextAlign.Center
                        )
                        val prog = state.downloadProgress
                        if (prog != null && prog.fraction < 1f) {
                            Spacer(Modifier.height(14.dp))
                            LinearProgressIndicator(
                                progress = { prog.fraction },
                                modifier = Modifier
                                    .fillMaxWidth(0.7f)
                                    .height(3.dp)
                                    .clip(RoundedCornerShape(2.dp)),
                                color = BlueOceanColors.CeruleanGlow,
                                trackColor = Color(0x331D4ED8)
                            )
                        } else if (!state.isInitializingModel) {
                            Spacer(Modifier.height(22.dp))
                            val starters = listOf(
                                "What happened in AI news today?",
                                "Turn on flashlight",
                                "Build an interactive solar system",
                                "Help me brainstorm ideas"
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                starters.forEach { sample ->
                                    Text(
                                        text = sample,
                                        color = BlueOceanColors.TextPrimary.copy(alpha = 0.88f),
                                        fontSize = 12.sp,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(16.dp))
                                            .background(Color(0x880B1C38))
                                            .border(1.dp, Color(0x3838BDF8), RoundedCornerShape(16.dp))
                                            .clickable { viewModel.submitQuery(sample) }
                                            .padding(horizontal = 12.dp, vertical = 7.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(24.dp)
                ) {
                    items(state.entries, key = { it.id }) { entry ->
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = entry.question,
                                style = MaterialTheme.typography.headlineSmall
                            )
                            if (entry.statusLine.isNotBlank()) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = entry.statusLine,
                                    color = BlueOceanColors.StarlightCyan.copy(alpha = 0.85f),
                                    fontSize = 11.5.sp
                                )
                            }
                            if (entry.swarmWorkers.isNotEmpty()) {
                                Spacer(Modifier.height(8.dp))
                                SwarmWorkerStrip(workers = entry.swarmWorkers)
                            }
                            if (entry.sources.isNotEmpty()) {
                                Spacer(Modifier.height(10.dp))
                                SourceCardStrip(
                                    sources = entry.sources,
                                    gyro = gyro,
                                    onSelectSource = { viewModel.peekSource(it) }
                                )
                            }
                            val entryPhotos = entry.photos.ifEmpty { listOfNotNull(entry.heroPhoto) }
                            if (entryPhotos.isNotEmpty()) {
                                Spacer(Modifier.height(10.dp))
                                OnlinePhotoGallery(
                                    photos = entryPhotos,
                                    gyro = gyro,
                                    onTapPhoto = { viewModel.peekPhoto(it) }
                                )
                            }
                            val hasPreAnswerStrip = entry.statusLine.isNotBlank() ||
                                entry.swarmWorkers.isNotEmpty() ||
                                entry.sources.isNotEmpty() ||
                                entryPhotos.isNotEmpty()
                            Spacer(Modifier.height(if (hasPreAnswerStrip) 12.dp else 6.dp))
                            val (cleanedAnswerText, inlineWidgets) = remember(entry.answer) {
                                InlineWidgetEngine.extractAndStrip(entry.answer)
                            }
                            RichMarkdownAnswer(
                                text = cleanedAnswerText.ifBlank { if (entry.isStreaming) "…" else "" },
                                sources = entry.sources,
                                gyro = gyro,
                                onSelectSource = { viewModel.peekSource(it) },
                                onTapPhoto = { viewModel.peekPhoto(it) }
                            )
                            if (inlineWidgets.isNotEmpty()) {
                                Spacer(Modifier.height(10.dp))
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    for (widget in inlineWidgets) {
                                        InlineWidgetCard(widget = widget)
                                    }
                                }
                            }
                            entry.canvasPayload?.let { canvas ->
                                Spacer(Modifier.height(12.dp))
                                CanvasPreviewCard(
                                    payload = canvas,
                                    onExportHtml = { viewModel.exportCanvasHtml(it) },
                                    onRetryCanvas = { viewModel.submitQuery(entry.question) }
                                )
                            }
                            if (!entry.isStreaming && cleanedAnswerText.isNotBlank()) {
                                val clipboard = LocalClipboardManager.current
                                Spacer(Modifier.height(10.dp))
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    MessageActionChip("Copy") {
                                        clipboard.setText(AnnotatedString(cleanedAnswerText))
                                    }
                                    MessageActionChip("Regenerate") {
                                        viewModel.submitQuery(entry.question)
                                    }
                                    MessageActionChip("Share") {
                                        runCatching {
                                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                                type = "text/plain"
                                                putExtra(Intent.EXTRA_TEXT, cleanedAnswerText)
                                            }
                                            context.startActivity(
                                                Intent.createChooser(shareIntent, "Share response")
                                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            )
                                        }
                                    }
                                }
                            }
                            if (entry.artifacts.isNotEmpty()) {
                                Spacer(Modifier.height(12.dp))
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    for (artifact in entry.artifacts) {
                                        DownloadableArtifactCard(
                                            artifact = artifact,
                                            isSaved = artifact.relativePath in state.savedArtifactPaths,
                                            onDownload = { viewModel.saveArtifactToDownloads(artifact) },
                                            onOpen = { viewModel.openArtifact(artifact) }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Transient notice toast pill
            AnimatedVisibility(visible = state.noticeBanner != null) {
                state.noticeBanner?.let { msg ->
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = msg,
                            color = BlueOceanColors.StarlightCyan,
                            fontSize = 12.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color(0xDD0B1C38))
                                .border(1.dp, BlueOceanColors.SpecularCyanRim, RoundedCornerShape(14.dp))
                                .clickable { viewModel.dismissNotice() }
                                .padding(horizontal = 14.dp, vertical = 7.dp)
                        )
                    }
                }
            }

            // Initial Chat / Task switch (disappears automatically after first message)
            AnimatedVisibility(
                visible = state.entries.isEmpty(),
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 2.dp),
                    contentAlignment = Alignment.Center
                ) {
                    SessionModeTogglePill(
                        selected = state.sessionMode,
                        onSelect = viewModel::setSessionMode
                    )
                }
            }

            // Floating Pelagic Mini-Call Bar when live voice call is minimized to browse chats
            AnimatedVisibility(
                visible = voiceState.isVoiceCallActive && state.isVoiceCallMinimized,
                enter = fadeIn() + slideInVertically(initialOffsetY = { it / 2 }),
                exit = fadeOut() + slideOutVertically(targetOffsetY = { it / 2 })
            ) {
                MiniVoiceCallBar(
                    voiceState = voiceState,
                    isGenerating = state.isGenerating,
                    onExpand = viewModel::expandVoiceCall,
                    onToggleMute = viewModel::toggleVoiceMute,
                    onEndCall = viewModel::endVoiceCall
                )
            }

            // Attached Image Preview Pill (shows OCR + Vision status right above composer)
            AnimatedVisibility(visible = state.attachedImageUri != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xDD0B1C38))
                        .border(1.dp, BlueOceanColors.SpecularCyanRim, RoundedCornerShape(14.dp))
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PhotoLibrary,
                        contentDescription = null,
                        tint = BlueOceanColors.StarlightCyan,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = state.attachedImageLabel ?: "Image attached",
                        color = BlueOceanColors.TextPrimary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Remove attached image",
                        tint = BlueOceanColors.TextMuted,
                        modifier = Modifier
                            .size(16.dp)
                            .clickable { viewModel.clearAttachedImage() }
                    )
                }
            }

            // Compact Image / Camera / Vault Document Action Strip
            AnimatedVisibility(visible = showAttachMenu) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xDD0D2140))
                            .border(1.dp, BlueOceanColors.SpecularCyanRim, RoundedCornerShape(14.dp))
                            .clickable {
                                showAttachMenu = false
                                photoPickerLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(Icons.Rounded.PhotoLibrary, null, tint = BlueOceanColors.StarlightCyan, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Photo", color = BlueOceanColors.TextPrimary, fontSize = 12.sp)
                    }
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xDD0D2140))
                            .border(1.dp, BlueOceanColors.SpecularCyanRim, RoundedCornerShape(14.dp))
                            .clickable {
                                showAttachMenu = false
                                cameraPermLauncher.launch(Manifest.permission.CAMERA)
                            }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(Icons.Rounded.CameraAlt, null, tint = BlueOceanColors.StarlightCyan, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Camera", color = BlueOceanColors.TextPrimary, fontSize = 12.sp)
                    }
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xDD0D2140))
                            .border(1.dp, BlueOceanColors.SpecularCyanRim, RoundedCornerShape(14.dp))
                            .clickable {
                                showAttachMenu = false
                                vaultDocLauncher.launch(arrayOf("text/*", "application/json", "application/markdown"))
                            }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(Icons.Rounded.Description, null, tint = BlueOceanColors.StarlightCyan, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Vault Doc", color = BlueOceanColors.TextPrimary, fontSize = 12.sp)
                    }
                }
            }

            // Floating 3D Glass Ask Capsule (fully autonomous search — no search toggle button)
            AskBarCapsule(
                text = state.inputText,
                isGenerating = state.isGenerating,
                isListening = voiceState.isListening && !voiceState.isVoiceCallActive,
                gyro = gyro,
                hasAttachment = state.attachedImageUri != null,
                onToggleAttachMenu = { showAttachMenu = !showAttachMenu },
                onTextChange = viewModel::onInputChange,
                onToggleMic = {
                    if (viewModel.hasRecordAudioPermission()) {
                        viewModel.toggleMicDictation()
                    } else {
                        pendingAudioAction = PendingAudioAction.MIC_DICTATION
                        audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                },
                onStartVoiceCall = {
                    if (viewModel.hasRecordAudioPermission()) {
                        viewModel.startVoiceCall()
                    } else {
                        pendingAudioAction = PendingAudioAction.VOICE_CALL
                        audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                },
                onOpenControls = { viewModel.setShowControlPanel(true) },
                onSend = {
                    showAttachMenu = false
                    viewModel.submitQuery()
                },
                onStop = viewModel::stopGeneration
            )
        }

        // Plane 2A: UE5 3D Floating Settings, System AI Setup, Model Vault, Thread Vault & Swarm Panel
        AnimatedVisibility(
            visible = state.showControlPanel,
            enter = fadeIn() + scaleIn(initialScale = 0.88f, animationSpec = spring(dampingRatio = 0.78f, stiffness = 360f)),
            exit = fadeOut() + scaleOut(targetScale = 0.90f),
            modifier = Modifier.align(Alignment.Center)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x55000000))
                    .clickable { viewModel.setShowControlPanel(false) },
                contentAlignment = Alignment.Center
            ) {
                SpatialControlPanel(
                    gyro = gyro,
                    hardwareProfile = state.hardwareProfile,
                    thermalBand = state.thermalBand,
                    thinkingLevel = state.thinkingLevel,
                    maxContextOverride = state.maxContextOverride,
                    activeContextTokens = state.activeContextTokens,
                    customPersona = state.customPersona,
                    memories = state.memories,
                    isMemoryEnabled = state.isMemoryEnabled,
                    selectedVoicePresetId = state.selectedVoicePresetId,
                    activeModelId = state.activeModelId,
                    installedModelIds = state.installedModelIds,
                    downloadProgress = state.downloadProgress,
                    tasks = state.tasks,
                    threads = state.threads,
                    searxngUrl = state.searxngUrl,
                    braveApiKey = state.braveApiKey,
                    isOfflineNeuralVoiceReady = voiceState.isOfflineNeuralVoiceReady,
                    githubUpdateRepo = state.githubUpdateRepo,
                    githubUpdateToken = state.githubUpdateToken,
                    updateStatusText = updateState.statusText,
                    isDefaultAssistantHeld = isDefaultAssistantHeld,
                    isScreenAgentEnabled = ScreenInteractionBridge.isConnectedFlow.collectAsState().value,
                    onSelectThinking = viewModel::setThinkingLevel,
                    onSelectMaxContext = viewModel::setMaxContextOverride,
                    onCustomPersonaChange = viewModel::setCustomPersona,
                    onToggleMemoryEnabled = viewModel::setMemoryEnabled,
                    onAddMemory = viewModel::addMemory,
                    onUpdateMemory = viewModel::updateMemory,
                    onTogglePinMemory = viewModel::togglePinMemory,
                    onDeleteMemory = viewModel::deleteMemory,
                    onClearAllMemories = viewModel::clearAllMemories,
                    onOpenImportMemories = { viewModel.openImportMemoriesSheet() },
                    onSelectVoicePreset = viewModel::selectVoicePreset,
                    onOpenAssistantSettings = {
                        val launchedRole = runCatching {
                            val rm = context.getSystemService(android.app.role.RoleManager::class.java)
                            if (rm != null && rm.isRoleAvailable(android.app.role.RoleManager.ROLE_ASSISTANT) &&
                                !rm.isRoleHeld(android.app.role.RoleManager.ROLE_ASSISTANT)
                            ) {
                                roleRequestLauncher.launch(rm.createRequestRoleIntent(android.app.role.RoleManager.ROLE_ASSISTANT))
                                true
                            } else {
                                false
                            }
                        }.getOrDefault(false)
                        if (!launchedRole) {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }.onFailure {
                                runCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                            }
                        }
                    },
                    onOpenAccessibilitySettings = {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    },
                    onOpenAppSettings = {
                        runCatching {
                            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", context.packageName, null)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(intent)
                        }
                    },
                    onSelectOrDownloadModel = viewModel::selectOrDownloadModel,
                    onDeleteDownloadedModel = viewModel::deleteDownloadedModel,
                    onImportLocalGguf = { ggufPicker.launch(arrayOf("*/*")) },
                    onNewThread = viewModel::startNewThread,
                    onOpenThread = viewModel::openThread,
                    onApproveTask = viewModel::approveTask,
                    onDenyTask = viewModel::denyTask,
                    onSearxngChange = viewModel::setSearxngUrl,
                    onBraveKeyChange = viewModel::setBraveApiKey,
                    onGithubRepoChange = viewModel::setGithubUpdateRepo,
                    onGithubTokenChange = viewModel::setGithubUpdateToken,
                    onCheckForUpdates = viewModel::checkForUpdatesNow,
                    onClose = { viewModel.setShowControlPanel(false) },
                    modifier = Modifier.clickable(enabled = false) {}
                )
            }
        }

        // Plane 2D: Import Memories Modal (from Settings -> Memories or chat bulk paste)
        AnimatedVisibility(
            visible = state.showImportMemoriesSheet,
            enter = fadeIn() + scaleIn(initialScale = 0.90f, animationSpec = spring(dampingRatio = 0.78f, stiffness = 360f)),
            exit = fadeOut() + scaleOut(targetScale = 0.92f),
            modifier = Modifier.align(Alignment.Center)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0x66000000))
                    .clickable { viewModel.closeImportMemoriesSheet() },
                contentAlignment = Alignment.Center
            ) {
                ImportMemoriesModal(
                    existingMemories = state.memories,
                    prefillText = state.prefillImportText,
                    onImport = viewModel::importMemoriesBatch,
                    onDismiss = viewModel::closeImportMemoriesSheet,
                    modifier = Modifier.clickable(enabled = false) {}
                )
            }
        }

        // Plane 2B: Floating 3D Citation Prism Peek
        AnimatedVisibility(
            visible = state.peekedSource != null,
            enter = fadeIn() + scaleIn(initialScale = 0.90f, animationSpec = spring(dampingRatio = 0.75f, stiffness = 400f)),
            exit = fadeOut() + scaleOut(targetScale = 0.92f),
            modifier = Modifier.align(Alignment.Center)
        ) {
            state.peekedSource?.let { src ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0x44000000))
                        .clickable { viewModel.peekSource(null) },
                    contentAlignment = Alignment.Center
                ) {
                    CitationPrismPeek(
                        source = src,
                        gyro = gyro,
                        onDismiss = { viewModel.peekSource(null) }
                    )
                }
            }
        }

        // Plane 2C: Floating 3D Online Photo Lightbox
        AnimatedVisibility(
            visible = state.peekedPhoto != null,
            enter = fadeIn() + scaleIn(initialScale = 0.90f, animationSpec = spring(dampingRatio = 0.75f, stiffness = 400f)),
            exit = fadeOut() + scaleOut(targetScale = 0.92f),
            modifier = Modifier.align(Alignment.Center)
        ) {
            state.peekedPhoto?.let { photo ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0x66000000))
                        .clickable { viewModel.peekPhoto(null) },
                    contentAlignment = Alignment.Center
                ) {
                    OnlinePhotoLightbox(
                        photo = photo,
                        gyro = gyro,
                        onDismiss = { viewModel.peekPhoto(null) }
                    )
                }
            }
        }

        // Subtle pelagic micro-bubble burst ONLY on app open and New Chat (dark theme unchanged)
        OceanBubbleBurst(burstKey = state.bubbleBurstKey)

        // Plane 3: Full-Screen Hands-Free Live Voice Call Overlay (Borderless App-Icon Wave + Shrinkable + Live Preview)
        AnimatedVisibility(
            visible = voiceState.isVoiceCallActive && !state.isVoiceCallMinimized,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            val latestEntry = state.entries.lastOrNull()
            val latestPhotos = latestEntry?.photos?.ifEmpty { listOfNotNull(latestEntry.heroPhoto) }.orEmpty()
                .ifEmpty { state.activeProject?.latestPhotos.orEmpty() }
            val latestSources = latestEntry?.sources.orEmpty()
            VoiceCallOverlay(
                voiceState = voiceState,
                isGenerating = state.isGenerating,
                lastUserText = latestEntry?.question.orEmpty(),
                lastAssistantText = latestEntry?.answer.orEmpty(),
                activeProject = state.activeProject,
                showWorkspacePreview = state.showVoiceWorkspacePreview,
                previewPhotos = latestPhotos,
                previewSources = latestSources,
                swarmWorkers = state.activeSwarmWorkers,
                previewCanvas = latestEntry?.canvasPayload,
                gyro = gyro,
                savedArtifactPaths = state.savedArtifactPaths,
                isCameraEnabled = state.isVoiceCallCameraEnabled,
                liveCameraVisionSummary = state.liveCallVisionSummary,
                onToggleCamera = {
                    if (state.isVoiceCallCameraEnabled) {
                        viewModel.setVoiceCallCameraEnabled(false)
                    } else {
                        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                        if (granted) {
                            viewModel.setVoiceCallCameraEnabled(true)
                        } else {
                            callCameraPermLauncher.launch(Manifest.permission.CAMERA)
                        }
                    }
                },
                onCameraVisionUpdated = viewModel::updateLiveCallVisionSummary,
                onMinimizeCall = viewModel::minimizeVoiceCall,
                onToggleMute = viewModel::toggleVoiceMute,
                onEndCall = viewModel::endVoiceCall,
                onDismissPreview = viewModel::dismissVoiceWorkspacePreview,
                onTapPhoto = { viewModel.peekPhoto(it) },
                onSelectSource = { viewModel.peekSource(it) },
                onSaveArtifact = viewModel::saveArtifactToDownloads,
                onOpenArtifact = viewModel::openArtifact,
                onExportCanvas = viewModel::exportCanvasHtml
            )
        }
    }
}

@Composable
private fun SessionModeTogglePill(
    selected: SessionMode,
    onSelect: (SessionMode) -> Unit
) {
    val pillShape = RoundedCornerShape(20.dp)
    Row(
        modifier = Modifier
            .clip(pillShape)
            .background(Color(0xBB0A1830))
            .border(1.dp, BlueOceanColors.Hairline, pillShape)
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        for (mode in SessionMode.entries) {
            val active = mode == selected
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(17.dp))
                    .background(
                        if (active) Brush.horizontalGradient(
                            listOf(BlueOceanColors.PelagicSapphire, BlueOceanColors.CeruleanGlow)
                        ) else Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent))
                    )
                    .clickable { onSelect(mode) }
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = mode.label,
                    color = if (active) Color.White else BlueOceanColors.TextSecondary,
                    fontSize = 12.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium
                )
            }
        }
    }
}

@Composable
private fun DownloadableArtifactCard(
    artifact: GeneratedArtifact,
    isSaved: Boolean,
    onDownload: () -> Unit,
    onOpen: () -> Unit
) {
    val cardShape = RoundedCornerShape(14.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(
                Brush.horizontalGradient(listOf(Color(0xCC0D2140), Color(0xCC08152B)))
            )
            .border(1.dp, BlueOceanColors.SpecularCyanRim.copy(alpha = 0.55f), cardShape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0x330EA5E9)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Description,
                    contentDescription = null,
                    tint = BlueOceanColors.StarlightCyan,
                    modifier = Modifier.size(19.dp)
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = artifact.fileName,
                    color = BlueOceanColors.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${artifact.extensionLabel} · ${artifact.formattedSize}",
                    color = BlueOceanColors.TextSecondary,
                    fontSize = 11.sp
                )
            }
        }

        Spacer(Modifier.width(8.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (isSaved) Color(0x3310B981) else Color(0x330EA5E9))
                    .clickable { onDownload() }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = if (isSaved) Icons.Rounded.Check else Icons.Rounded.Download,
                    contentDescription = "Save to Downloads",
                    tint = if (isSaved) Color(0xFF34D399) else BlueOceanColors.StarlightCyan,
                    modifier = Modifier.size(15.dp)
                )
                Text(
                    text = if (isSaved) "Saved" else "Save",
                    color = if (isSaved) Color(0xFF34D399) else BlueOceanColors.StarlightCyan,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0x2264748B))
                    .clickable { onOpen() }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                    contentDescription = "Open file",
                    tint = BlueOceanColors.TextPrimary,
                    modifier = Modifier.size(15.dp)
                )
            }
        }
    }
}

@Composable
private fun CitedAnswerText(
    answer: String,
    sources: List<WebSource>,
    onCitationTap: (WebSource) -> Unit
) {
    val byIndex = sources.associateBy { it.index }
    val regex = Regex("\\[(\\d{1,2})]")
    val annotated = buildAnnotatedString {
        var cursor = 0
        for (m in regex.findAll(answer)) {
            if (m.range.first > cursor) {
                append(answer.substring(cursor, m.range.first))
            }
            val idx = m.groupValues[1].toIntOrNull()
            val src = if (idx != null) byIndex[idx] else null
            if (src != null) {
                withLink(
                    LinkAnnotation.Clickable(
                        tag = "cite_$idx",
                        linkInteractionListener = { onCitationTap(src) }
                    )
                ) {
                    withStyle(
                        SpanStyle(
                            color = BlueOceanColors.StarlightCyan,
                            fontWeight = FontWeight.SemiBold,
                            background = Color(0x2A0EA5E9)
                        )
                    ) {
                        append(" [$idx] ")
                    }
                }
            } else {
                append(m.value)
            }
            cursor = m.range.last + 1
        }
        if (cursor < answer.length) {
            append(answer.substring(cursor))
        }
    }

    Text(
        text = annotated,
        style = MaterialTheme.typography.bodyLarge
    )
}


@Composable
private fun MessageActionChip(label: String, onClick: () -> Unit) {
    Text(
        text = label,
        color = BlueOceanColors.TextSecondary,
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Color(0x550C1D36))
            .border(1.dp, Color(0x3338BDF8), RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 4.dp)
    )
}
