package com.blueocean.ai.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.blueocean.ai.data.AgentTaskRecord
import com.blueocean.ai.data.AgentTaskStatus
import com.blueocean.ai.data.ThreadSummary
import com.blueocean.ai.engine.ModelCatalog
import com.blueocean.ai.engine.ModelInstallProgress
import com.blueocean.ai.engine.ModelSpec
import com.blueocean.ai.engine.ThinkingLevel
import com.blueocean.ai.hardware.DeviceHardwareProfile
import com.blueocean.ai.hardware.ThermalBand
import com.blueocean.ai.ui.motion.GyroParallax
import com.blueocean.ai.ui.motion.spatialTiltCard
import com.blueocean.ai.ui.theme.BlueOceanColors
import com.blueocean.ai.voice.FemaleVoicePreset
import com.blueocean.ai.voice.FemaleVoicePresets

/**
 * Option B's Unreal Engine 5-style floating 3D obsidian-sapphire glass Control,
 * Female Voice Selector, System AI Agent Setup, Model Vault, Thread Vault & Neon Swarm Task Board panel.
 */
@Composable
fun SpatialControlPanel(
    gyro: GyroParallax,
    hardwareProfile: DeviceHardwareProfile,
    thermalBand: ThermalBand,
    thinkingLevel: ThinkingLevel,
    selectedVoicePresetId: String,
    activeModelId: String,
    installedModelIds: Set<String>,
    downloadProgress: ModelInstallProgress?,
    tasks: List<AgentTaskRecord>,
    threads: List<ThreadSummary>,
    searxngUrl: String,
    braveApiKey: String,
    isOfflineNeuralVoiceReady: Boolean,
    githubUpdateRepo: String,
    githubUpdateToken: String,
    updateStatusText: String,
    isDefaultAssistantHeld: Boolean = false,
    isScreenAgentEnabled: Boolean,
    onSelectThinking: (ThinkingLevel) -> Unit,
    onSelectVoicePreset: (FemaleVoicePreset) -> Unit,
    onOpenAssistantSettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onSelectOrDownloadModel: (ModelSpec) -> Unit,
    onImportLocalGguf: () -> Unit,
    onNewThread: () -> Unit,
    onOpenThread: (Long) -> Unit,
    onApproveTask: (Long) -> Unit,
    onDenyTask: (Long) -> Unit,
    onSearxngChange: (String) -> Unit,
    onBraveKeyChange: (String) -> Unit,
    onGithubRepoChange: (String) -> Unit,
    onGithubTokenChange: (String) -> Unit,
    onCheckForUpdates: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val panelShape = RoundedCornerShape(22.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 24.dp)
            .spatialTiltCard(gyro = gyro, depthMultiplier = 1.4f)
            .clip(panelShape)
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xEB102242), Color(0xEB071124))
                )
            )
            .border(
                width = 1.dp,
                brush = Brush.linearGradient(
                    listOf(
                        BlueOceanColors.StarlightCyan.copy(alpha = 0.55f),
                        BlueOceanColors.PelagicSapphire.copy(alpha = 0.25f)
                    )
                ),
                shape = panelShape
            )
            .padding(18.dp)
            .verticalScroll(rememberScrollState())
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("BLUEOCEAN CORE", color = BlueOceanColors.StarlightCyan, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Text(
                    text = "${hardwareProfile.badgeLabel} · ${thermalBand.label}",
                    color = BlueOceanColors.TextSecondary,
                    fontSize = 11.5.sp
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "+ New",
                    color = BlueOceanColors.TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x331D4ED8))
                        .clickable { onNewThread() }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                )
                Text(
                    text = "Done",
                    color = BlueOceanColors.StarlightCyan,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x2238BDF8))
                        .clickable { onClose() }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        // Thinking Level segmented bar
        Text("THINKING LEVEL", color = BlueOceanColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0x66040B18))
                .border(1.dp, BlueOceanColors.Hairline, RoundedCornerShape(12.dp))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            for (level in ThinkingLevel.entries) {
                val selected = level == thinkingLevel
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(9.dp))
                        .background(
                            if (selected) Brush.horizontalGradient(
                                listOf(BlueOceanColors.PelagicSapphire, BlueOceanColors.CeruleanGlow)
                            ) else Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent))
                        )
                        .clickable { onSelectThinking(level) }
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = level.label,
                        color = if (selected) Color.White else BlueOceanColors.TextSecondary,
                        fontSize = 11.5.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        // Female-Only Natural Voice Selector (4 distinct options with tap-to-preview)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("ON-DEVICE NEURAL VOICE (FEMALE)", color = BlueOceanColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Text(
                text = if (isOfflineNeuralVoiceReady) "KOKORO 82M · ${FemaleVoicePresets.byId(selectedVoicePresetId).displayName}" else "SETUP · ${FemaleVoicePresets.byId(selectedVoicePresetId).displayName}",
                color = BlueOceanColors.StarlightCyan,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(Modifier.height(8.dp))
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            FemaleVoicePresets.all.chunked(2).forEach { rowPresets ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    for (preset in rowPresets) {
                        val selected = preset.id.equals(selectedVoicePresetId, ignoreCase = true)
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (selected) Color(0x330EA5E9) else Color(0x44040B18))
                                .border(
                                    1.dp,
                                    if (selected) BlueOceanColors.CeruleanGlow else BlueOceanColors.Hairline,
                                    RoundedCornerShape(12.dp)
                                )
                                .clickable { onSelectVoicePreset(preset) }
                                .padding(horizontal = 10.dp, vertical = 9.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = preset.displayName,
                                    color = if (selected) Color.White else BlueOceanColors.TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                if (selected) {
                                    Text(
                                        text = "ACTIVE",
                                        color = BlueOceanColors.StarlightCyan,
                                        fontSize = 9.5.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = preset.subtitle,
                                color = BlueOceanColors.TextSecondary,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        // System-Wide Android 15 AI Assistant & Screen Interaction Setup
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("SYSTEM AI AGENT (HOLD AI BUTTON)", color = BlueOceanColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            val allReady = isDefaultAssistantHeld && isScreenAgentEnabled
            Text(
                text = when {
                    allReady -> "GEMINI-MODE ON"
                    isScreenAgentEnabled -> "SCREEN ON"
                    isDefaultAssistantHeld -> "OVERLAY ON"
                    else -> "SETUP"
                },
                color = if (allReady || isScreenAgentEnabled || isDefaultAssistantHeld) Color(0xFF34D399) else BlueOceanColors.StarlightCyan,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(Modifier.height(8.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0x44040B18))
                .border(1.dp, BlueOceanColors.Hairline, RoundedCornerShape(12.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Hold your phone's AI / Side button on any screen to summon BlueOcean's Gemini-style overlay with Circle to Search, screen analysis, web search, and tap/type/app control.",
                color = BlueOceanColors.TextSecondary,
                fontSize = 11.5.sp,
                lineHeight = 16.sp
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (isDefaultAssistantHeld) Brush.horizontalGradient(listOf(Color(0xFF065F46), Color(0xFF10B981)))
                            else Brush.horizontalGradient(listOf(BlueOceanColors.PelagicSapphire, BlueOceanColors.CeruleanGlow))
                        )
                        .clickable { onOpenAssistantSettings() }
                        .padding(vertical = 8.dp, horizontal = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (isDefaultAssistantHeld) "1. Default AI ✓" else "1. Default AI",
                        color = Color.White,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (isScreenAgentEnabled) Color(0x3310B981) else Color(0x330EA5E9))
                        .clickable { onOpenAccessibilitySettings() }
                        .padding(vertical = 8.dp, horizontal = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (isScreenAgentEnabled) "2. Screen Active" else "2. Screen Agent",
                        color = if (isScreenAgentEnabled) Color(0xFF34D399) else BlueOceanColors.StarlightCyan,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            Text(
                text = "Sideloaded APK on One UI 7? Tap here → ⋮ → Allow restricted settings first",
                color = BlueOceanColors.StarlightCyan.copy(alpha = 0.85f),
                fontSize = 11.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0x2238BDF8))
                    .clickable { onOpenAppSettings() }
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            )
        }

        Spacer(Modifier.height(14.dp))

        // On-Device Model Vault + SAF Local Import
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("ON-DEVICE MODEL VAULT", color = BlueOceanColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Text(
                text = "Import .gguf",
                color = BlueOceanColors.StarlightCyan,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0x2238BDF8))
                    .clickable { onImportLocalGguf() }
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
        Spacer(Modifier.height(8.dp))
        for (model in ModelCatalog.allModels) {
            val installed = model.id in installedModelIds
            val active = model.id == activeModelId
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (active) Color(0x330EA5E9) else Color(0x44040B18))
                    .border(
                        1.dp,
                        if (active) BlueOceanColors.CeruleanGlow else BlueOceanColors.Hairline,
                        RoundedCornerShape(12.dp)
                    )
                    .clickable { onSelectOrDownloadModel(model) }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(model.displayName, color = BlueOceanColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text("${model.role} · ${model.sizeMb} MB", color = BlueOceanColors.TextSecondary, fontSize = 11.sp)
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = when { active -> "ACTIVE"; installed -> "LOAD"; else -> "GET" },
                    color = if (active) BlueOceanColors.StarlightCyan else BlueOceanColors.TextPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        if (downloadProgress != null && downloadProgress.fraction < 1f) {
            Spacer(Modifier.height(6.dp))
            Text(downloadProgress.stage, color = BlueOceanColors.StarlightCyan, fontSize = 11.sp)
            Spacer(Modifier.height(4.dp))
            LinearProgressIndicator(
                progress = { downloadProgress.fraction },
                modifier = Modifier.fillMaxWidth().height(3.dp),
                color = BlueOceanColors.CeruleanGlow,
                trackColor = Color(0x331D4ED8)
            )
        }

        // Recent Persistent Threads
        if (threads.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            Text("SAVED THREADS", color = BlueOceanColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            for (t in threads.take(4)) {
                Text(
                    text = t.title,
                    color = BlueOceanColors.TextPrimary,
                    fontSize = 12.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0x44040B18))
                        .clickable { onOpenThread(t.id) }
                        .padding(horizontal = 10.dp, vertical = 8.dp)
                )
            }
        }

        Spacer(Modifier.height(14.dp))

        // Neon Swarm & Task Board
        Text("AGENT SWARM & TASK BOARD", color = BlueOceanColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        if (tasks.isEmpty()) {
            Text(
                text = "Try /swarm, /gauntlet, /plan, /goal, /learn, /schedule, or /calc in the ask bar.",
                color = BlueOceanColors.TextMuted,
                fontSize = 12.sp
            )
        } else {
            for (task in tasks.take(5)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0x44040B18))
                        .border(1.dp, BlueOceanColors.Hairline, RoundedCornerShape(12.dp))
                        .padding(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(task.title, color = BlueOceanColors.TextPrimary, fontSize = 12.5.sp, modifier = Modifier.weight(1f))
                        Spacer(Modifier.width(8.dp))
                        Text(task.status.label, color = BlueOceanColors.StarlightCyan, fontSize = 10.5.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.height(5.dp))
                    LinearProgressIndicator(
                        progress = { task.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(2.5.dp),
                        color = BlueOceanColors.CeruleanGlow,
                        trackColor = Color(0x331D4ED8)
                    )
                    if (task.status == AgentTaskStatus.NEEDS_APPROVAL) {
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "Allow",
                                color = Color.White,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(BlueOceanColors.CeruleanGlow)
                                    .clickable { onApproveTask(task.id) }
                                    .padding(horizontal = 12.dp, vertical = 5.dp)
                            )
                            Text(
                                text = "Deny",
                                color = BlueOceanColors.TextSecondary,
                                fontSize = 11.5.sp,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color(0x3364748B))
                                    .clickable { onDenyTask(task.id) }
                                    .padding(horizontal = 12.dp, vertical = 5.dp)
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        // Search privacy endpoints
        Text("SEARCH BACKENDS (OPTIONAL)", color = BlueOceanColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = searxngUrl,
            onValueChange = onSearxngChange,
            singleLine = true,
            placeholder = { Text("SearXNG URL (blank = DDG Lite)", fontSize = 12.sp, color = BlueOceanColors.TextMuted) },
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = BlueOceanColors.CeruleanGlow,
                unfocusedBorderColor = BlueOceanColors.Hairline,
                focusedTextColor = BlueOceanColors.TextPrimary,
                unfocusedTextColor = BlueOceanColors.TextPrimary
            ),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = braveApiKey,
            onValueChange = onBraveKeyChange,
            singleLine = true,
            placeholder = { Text("Brave Search BYOK key (optional)", fontSize = 12.sp, color = BlueOceanColors.TextMuted) },
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = BlueOceanColors.CeruleanGlow,
                unfocusedBorderColor = BlueOceanColors.Hairline,
                focusedTextColor = BlueOceanColors.TextPrimary,
                unfocusedTextColor = BlueOceanColors.TextPrimary
            ),
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(14.dp))

        // Private GitHub Launch Auto-Updater
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("PRIVATE GITHUB AUTO-UPDATER", color = BlueOceanColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Text(
                text = "Check Now",
                color = BlueOceanColors.StarlightCyan,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0x2238BDF8))
                    .clickable { onCheckForUpdates() }
                    .padding(horizontal = 9.dp, vertical = 4.dp)
            )
        }
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = githubUpdateRepo,
            onValueChange = onGithubRepoChange,
            singleLine = true,
            placeholder = { Text("owner/repo (private GitHub repo)", fontSize = 12.sp, color = BlueOceanColors.TextMuted) },
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = BlueOceanColors.CeruleanGlow,
                unfocusedBorderColor = BlueOceanColors.Hairline,
                focusedTextColor = BlueOceanColors.TextPrimary,
                unfocusedTextColor = BlueOceanColors.TextPrimary
            ),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = githubUpdateToken,
            onValueChange = onGithubTokenChange,
            singleLine = true,
            placeholder = { Text("GitHub Fine-Grained PAT (Contents: Read)", fontSize = 12.sp, color = BlueOceanColors.TextMuted) },
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = BlueOceanColors.CeruleanGlow,
                unfocusedBorderColor = BlueOceanColors.Hairline,
                focusedTextColor = BlueOceanColors.TextPrimary,
                unfocusedTextColor = BlueOceanColors.TextPrimary
            ),
            modifier = Modifier.fillMaxWidth()
        )
        if (updateStatusText.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = updateStatusText,
                color = BlueOceanColors.StarlightCyan,
                fontSize = 11.5.sp
            )
        }
    }
}
