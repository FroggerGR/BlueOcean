package com.blueocean.ai.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.blueocean.ai.data.AgentTaskRecord
import com.blueocean.ai.data.AgentTaskStatus
import com.blueocean.ai.data.MemoryManager
import com.blueocean.ai.data.UserMemory
import com.blueocean.ai.data.ThreadSummary
import com.blueocean.ai.engine.BlueOceanCoreRuntime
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

private enum class ControlPanelTab(val label: String) {
    CORE("Core"),
    MEMORIES("Memories"),
    MODELS("Models"),
    TASKS("Tasks")
}

/**
 * Floating 3D obsidian-sapphire glass Settings & Control Panel with 4 dedicated tabs:
 * - Core: 5-tier Thinking Level, Max Context (up to 16K), Custom Persona, Neural Voice, System AI Agent, Search & Updater
 * - Memories: Google Gemini / ChatGPT-style persistent memory vault with search, category filters, manual add/edit/pin/delete, and Import from AI
 * - Models: Curated 4-model Snapdragon vault with download, activate, delete storage, and GGUF import
 * - Tasks: Saved Threads & Swarm Task Board
 */
@Composable
fun SpatialControlPanel(
    gyro: GyroParallax,
    hardwareProfile: DeviceHardwareProfile,
    thermalBand: ThermalBand,
    thinkingLevel: ThinkingLevel,
    maxContextOverride: Int,
    activeContextTokens: Int,
    customPersona: String,
    memories: List<UserMemory>,
    isMemoryEnabled: Boolean,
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
    onSelectMaxContext: (Int) -> Unit,
    onCustomPersonaChange: (String) -> Unit,
    onToggleMemoryEnabled: (Boolean) -> Unit,
    onAddMemory: (String, String, Boolean) -> Unit,
    onUpdateMemory: (Long, String, String, Boolean) -> Unit,
    onTogglePinMemory: (Long) -> Unit,
    onDeleteMemory: (Long) -> Unit,
    onClearAllMemories: () -> Unit,
    onOpenImportMemories: () -> Unit,
    onSelectVoicePreset: (FemaleVoicePreset) -> Unit,
    onOpenAssistantSettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onSelectOrDownloadModel: (ModelSpec) -> Unit,
    onDeleteDownloadedModel: (ModelSpec) -> Unit,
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
    var activeTab by remember { mutableStateOf(ControlPanelTab.CORE) }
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
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val caps = BlueOceanCoreRuntime.llamaBridge.capabilities()
                val computeLabel = buildList {
                    if ((caps and com.blueocean.ai.engine.NativeLlamaBridge.CAP_VULKAN_GPU) != 0) add("Vulkan GPU")
                    if ((caps and com.blueocean.ai.engine.NativeLlamaBridge.CAP_KLEIDIAI) != 0) add("KleidiAI")
                    if ((caps and com.blueocean.ai.engine.NativeLlamaBridge.CAP_KV_Q8_0) != 0) add("Q8 KV")
                    add("${hardwareProfile.generation.optimalDecodeThreads}D/${hardwareProfile.generation.optimalBatchThreads}P")
                }.joinToString(" · ")
                Text(
                    text = computeLabel,
                    color = BlueOceanColors.StarlightCyan.copy(alpha = 0.78f),
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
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

        Spacer(Modifier.height(12.dp))

        // Top 4-Tab Bar: Core | Memories | Models | Tasks
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0x77040B18))
                .border(1.dp, BlueOceanColors.Hairline, RoundedCornerShape(12.dp))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            for (tab in ControlPanelTab.entries) {
                val selected = tab == activeTab
                val badgeText = if (tab == ControlPanelTab.MEMORIES && memories.isNotEmpty()) {
                    "${tab.label} (${memories.size})"
                } else {
                    tab.label
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(9.dp))
                        .background(
                            if (selected) Brush.horizontalGradient(
                                listOf(BlueOceanColors.PelagicSapphire, BlueOceanColors.CeruleanGlow)
                            ) else Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent))
                        )
                        .clickable { activeTab = tab }
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = badgeText,
                        color = if (selected) Color.White else BlueOceanColors.TextSecondary,
                        fontSize = 11.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        when (activeTab) {
            ControlPanelTab.CORE -> CoreSettingsSection(
                hardwareProfile = hardwareProfile,
                thinkingLevel = thinkingLevel,
                maxContextOverride = maxContextOverride,
                activeContextTokens = activeContextTokens,
                customPersona = customPersona,
                selectedVoicePresetId = selectedVoicePresetId,
                isOfflineNeuralVoiceReady = isOfflineNeuralVoiceReady,
                isDefaultAssistantHeld = isDefaultAssistantHeld,
                isScreenAgentEnabled = isScreenAgentEnabled,
                searxngUrl = searxngUrl,
                braveApiKey = braveApiKey,
                githubUpdateRepo = githubUpdateRepo,
                githubUpdateToken = githubUpdateToken,
                updateStatusText = updateStatusText,
                onSelectThinking = onSelectThinking,
                onSelectMaxContext = onSelectMaxContext,
                onCustomPersonaChange = onCustomPersonaChange,
                onSelectVoicePreset = onSelectVoicePreset,
                onOpenAssistantSettings = onOpenAssistantSettings,
                onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                onOpenAppSettings = onOpenAppSettings,
                onSearxngChange = onSearxngChange,
                onBraveKeyChange = onBraveKeyChange,
                onGithubRepoChange = onGithubRepoChange,
                onGithubTokenChange = onGithubTokenChange,
                onCheckForUpdates = onCheckForUpdates
            )

            ControlPanelTab.MEMORIES -> MemoriesTabSection(
                memories = memories,
                isMemoryEnabled = isMemoryEnabled,
                onToggleMemoryEnabled = onToggleMemoryEnabled,
                onAddMemory = onAddMemory,
                onUpdateMemory = onUpdateMemory,
                onTogglePinMemory = onTogglePinMemory,
                onDeleteMemory = onDeleteMemory,
                onClearAllMemories = onClearAllMemories,
                onOpenImportMemories = onOpenImportMemories
            )

            ControlPanelTab.MODELS -> ModelsTabSection(
                activeModelId = activeModelId,
                installedModelIds = installedModelIds,
                downloadProgress = downloadProgress,
                onSelectOrDownloadModel = onSelectOrDownloadModel,
                onDeleteDownloadedModel = onDeleteDownloadedModel,
                onImportLocalGguf = onImportLocalGguf
            )

            ControlPanelTab.TASKS -> TasksTabSection(
                threads = threads,
                tasks = tasks,
                onOpenThread = onOpenThread,
                onApproveTask = onApproveTask,
                onDenyTask = onDenyTask
            )
        }
    }
}

@Composable
private fun CoreSettingsSection(
    hardwareProfile: DeviceHardwareProfile,
    thinkingLevel: ThinkingLevel,
    maxContextOverride: Int,
    activeContextTokens: Int,
    customPersona: String,
    selectedVoicePresetId: String,
    isOfflineNeuralVoiceReady: Boolean,
    isDefaultAssistantHeld: Boolean,
    isScreenAgentEnabled: Boolean,
    searxngUrl: String,
    braveApiKey: String,
    githubUpdateRepo: String,
    githubUpdateToken: String,
    updateStatusText: String,
    onSelectThinking: (ThinkingLevel) -> Unit,
    onSelectMaxContext: (Int) -> Unit,
    onCustomPersonaChange: (String) -> Unit,
    onSelectVoicePreset: (FemaleVoicePreset) -> Unit,
    onOpenAssistantSettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onSearxngChange: (String) -> Unit,
    onBraveKeyChange: (String) -> Unit,
    onGithubRepoChange: (String) -> Unit,
    onGithubTokenChange: (String) -> Unit,
    onCheckForUpdates: () -> Unit
) {
    // 5-Tier Thinking Level segmented bar
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("THINKING LEVEL", color = BlueOceanColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Text(
            text = if (thinkingLevel == ThinkingLevel.OFF) "Direct · 0 think tok"
            else "Up to ${thinkingLevel.maxThinkTokens(activeContextTokens)} think tok",
            color = BlueOceanColors.StarlightCyan,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Bold
        )
    }
    Spacer(Modifier.height(8.dp))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0x66040B18))
            .border(1.dp, BlueOceanColors.Hairline, RoundedCornerShape(12.dp))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp)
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
                    fontSize = 10.5.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1
                )
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    // Max Context Window Selector (Auto / 4K / 8K / 16K)
    val safeCeiling = BlueOceanCoreRuntime.safeMaxContextTokens(hardwareProfile)
    val contextOptions = buildList {
        add(0 to "Auto")
        add(4096 to "4K")
        if (safeCeiling >= 8192) add(8192 to "8K")
        if (safeCeiling >= 16384) add(16384 to "16K")
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("CONTEXT WINDOW", color = BlueOceanColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Text(
            text = "Active: ${activeContextTokens / 1024}K (Max ${safeCeiling / 1024}K)",
            color = BlueOceanColors.StarlightCyan,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Bold
        )
    }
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
        for ((tokVal, label) in contextOptions) {
            val selected = maxContextOverride == tokVal
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(9.dp))
                    .background(
                        if (selected) Brush.horizontalGradient(
                            listOf(BlueOceanColors.PelagicSapphire, BlueOceanColors.CeruleanGlow)
                        ) else Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent))
                    )
                    .clickable { onSelectMaxContext(tokVal) }
                    .padding(vertical = 7.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    color = if (selected) Color.White else BlueOceanColors.TextSecondary,
                    fontSize = 11.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                )
            }
        }
    }

    Spacer(Modifier.height(14.dp))

    // Custom Instructions / Persona
    Text("CUSTOM INSTRUCTIONS / PERSONA", color = BlueOceanColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(6.dp))
    OutlinedTextField(
        value = customPersona,
        onValueChange = onCustomPersonaChange,
        minLines = 2,
        maxLines = 4,
        placeholder = {
            Text(
                "Optional extra instructions, tone, or worldview rules applied to every chat…",
                fontSize = 11.5.sp,
                color = BlueOceanColors.TextMuted
            )
        },
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = BlueOceanColors.CeruleanGlow,
            unfocusedBorderColor = BlueOceanColors.Hairline,
            focusedTextColor = BlueOceanColors.TextPrimary,
            unfocusedTextColor = BlueOceanColors.TextPrimary
        ),
        modifier = Modifier.fillMaxWidth()
    )

    Spacer(Modifier.height(14.dp))

    // Female-Only Natural Voice Selector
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

    // System-Wide AI Assistant & Screen Interaction Setup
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
            text = "Hold your phone's AI / Side button on any screen to summon the glowing frosted-glass overlay with Circle to Search, screen analysis, and device tools.",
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
                        visualTransformation = PasswordVisualTransformation(),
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

    // GitHub Launch Auto-Updater
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("GITHUB AUTO-UPDATER", color = BlueOceanColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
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
        placeholder = { Text("owner/repo (GitHub repo)", fontSize = 12.sp, color = BlueOceanColors.TextMuted) },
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
                        visualTransformation = PasswordVisualTransformation(),
        placeholder = { Text("GitHub PAT (optional for public repos)", fontSize = 12.sp, color = BlueOceanColors.TextMuted) },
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

@Composable
private fun MemoriesTabSection(
    memories: List<UserMemory>,
    isMemoryEnabled: Boolean,
    onToggleMemoryEnabled: (Boolean) -> Unit,
    onAddMemory: (String, String, Boolean) -> Unit,
    onUpdateMemory: (Long, String, String, Boolean) -> Unit,
    onTogglePinMemory: (Long) -> Unit,
    onDeleteMemory: (Long) -> Unit,
    onClearAllMemories: () -> Unit,
    onOpenImportMemories: () -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf<String?>(null) }
    var showAddForm by remember { mutableStateOf(false) }
    var newMemoryText by remember { mutableStateOf("") }
    var newMemoryCategory by remember { mutableStateOf("facts") }
    var newMemoryPinned by remember { mutableStateOf(false) }
    var editingId by remember { mutableStateOf<Long?>(null) }
    var editBuffer by remember { mutableStateOf("") }
    var confirmClearAll by remember { mutableStateOf(false) }

    val estTokens = remember(memories) {
        (memories.sumOf { it.content.length } / 4).coerceAtLeast(0)
    }

    // Master Enable Memory switch + Token badge
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0x55040B18))
            .border(1.dp, BlueOceanColors.Hairline, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Saved Memories", color = BlueOceanColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(
                text = "${memories.size} memories · ~$estTokens tok · 100% on-device",
                color = BlueOceanColors.TextSecondary,
                fontSize = 11.sp
            )
        }
        Switch(
            checked = isMemoryEnabled,
            onCheckedChange = onToggleMemoryEnabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = BlueOceanColors.CeruleanGlow
            )
        )
    }

    Spacer(Modifier.height(10.dp))

    // Primary Actions: + Add Memory | Import from AI
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(10.dp))
                .background(Brush.horizontalGradient(listOf(BlueOceanColors.PelagicSapphire, BlueOceanColors.CeruleanGlow)))
                .clickable { showAddForm = !showAddForm }
                .padding(vertical = 9.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (showAddForm) "Close Form" else "+ Add Memory",
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Box(
            modifier = Modifier
                .weight(1.1f)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0x330EA5E9))
                .border(1.dp, BlueOceanColors.CeruleanGlow.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                .clickable { onOpenImportMemories() }
                .padding(vertical = 9.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "Import from AI",
                color = BlueOceanColors.StarlightCyan,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }

    // Inline Add Memory form
    if (showAddForm) {
        Spacer(Modifier.height(10.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0x66040B18))
                .border(1.dp, BlueOceanColors.CeruleanGlow.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = newMemoryText,
                onValueChange = { newMemoryText = it },
                placeholder = { Text("e.g., I live in Alabama and prefer concise answers", fontSize = 12.sp, color = BlueOceanColors.TextMuted) },
                minLines = 2,
                maxLines = 4,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = BlueOceanColors.CeruleanGlow,
                    unfocusedBorderColor = BlueOceanColors.Hairline,
                    focusedTextColor = BlueOceanColors.TextPrimary,
                    unfocusedTextColor = BlueOceanColors.TextPrimary
                ),
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                for (cat in MemoryManager.VALID_CATEGORIES) {
                    val active = cat == newMemoryCategory
                    Text(
                        text = cat.replaceFirstChar { it.uppercase() },
                        color = if (active) Color.White else BlueOceanColors.TextSecondary,
                        fontSize = 11.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (active) BlueOceanColors.CeruleanGlow else Color(0x331E293B))
                            .clickable { newMemoryCategory = cat }
                            .padding(horizontal = 9.dp, vertical = 5.dp)
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (newMemoryPinned) "★ Pinned (always active)" else "☆ Pin to always include",
                    color = if (newMemoryPinned) Color(0xFFFBBF24) else BlueOceanColors.TextSecondary,
                    fontSize = 11.5.sp,
                    modifier = Modifier.clickable { newMemoryPinned = !newMemoryPinned }
                )
                Text(
                    text = "Save",
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(BlueOceanColors.CeruleanGlow)
                        .clickable {
                            if (newMemoryText.trim().length >= 3) {
                                onAddMemory(newMemoryText.trim(), newMemoryCategory, newMemoryPinned)
                                newMemoryText = ""
                                newMemoryPinned = false
                                showAddForm = false
                            }
                        }
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                )
            }
        }
    }

    Spacer(Modifier.height(10.dp))

    // Search + Category Filter Chips
    OutlinedTextField(
        value = searchQuery,
        onValueChange = { searchQuery = it },
        singleLine = true,
        placeholder = { Text("Search memories…", fontSize = 12.sp, color = BlueOceanColors.TextMuted) },
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = BlueOceanColors.CeruleanGlow,
            unfocusedBorderColor = BlueOceanColors.Hairline,
            focusedTextColor = BlueOceanColors.TextPrimary,
            unfocusedTextColor = BlueOceanColors.TextPrimary
        ),
        modifier = Modifier.fillMaxWidth()
    )

    Spacer(Modifier.height(8.dp))

    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        val allActive = selectedCategory == null
        Text(
            text = "All",
            color = if (allActive) Color.White else BlueOceanColors.TextSecondary,
            fontSize = 11.sp,
            fontWeight = if (allActive) FontWeight.Bold else FontWeight.Medium,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(if (allActive) BlueOceanColors.CeruleanGlow else Color(0x331E293B))
                .clickable { selectedCategory = null }
                .padding(horizontal = 10.dp, vertical = 5.dp)
        )
        for (cat in MemoryManager.VALID_CATEGORIES) {
            val active = selectedCategory == cat
            Text(
                text = cat.replaceFirstChar { it.uppercase() },
                color = if (active) Color.White else BlueOceanColors.TextSecondary,
                fontSize = 11.sp,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (active) BlueOceanColors.CeruleanGlow else Color(0x331E293B))
                    .clickable { selectedCategory = cat }
                    .padding(horizontal = 10.dp, vertical = 5.dp)
            )
        }
    }

    Spacer(Modifier.height(10.dp))

    val filtered = remember(memories, searchQuery, selectedCategory) {
        memories.filter { m ->
            (selectedCategory == null || m.category == selectedCategory) &&
                (searchQuery.isBlank() || m.content.contains(searchQuery.trim(), ignoreCase = true))
        }
    }

    if (filtered.isEmpty()) {
        Text(
            text = if (memories.isEmpty()) {
                "No memories yet. Tell the AI \"Remember that...\" in chat, tap + Add Memory, or tap Import from AI to bring memories from ChatGPT or Gemini."
            } else {
                "No memories match this filter."
            },
            color = BlueOceanColors.TextMuted,
            fontSize = 12.sp,
            lineHeight = 17.sp
        )
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (mem in filtered) {
                val isEditing = editingId == mem.id
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (mem.isPinned) Color(0x331E3A8A) else Color(0x44040B18))
                        .border(
                            1.dp,
                            if (mem.isPinned) BlueOceanColors.CeruleanGlow.copy(alpha = 0.7f) else BlueOceanColors.Hairline,
                            RoundedCornerShape(12.dp)
                        )
                        .padding(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = mem.category.uppercase(),
                                color = BlueOceanColors.StarlightCyan,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "· ${mem.source.lowercase().replaceFirstChar { it.uppercase() }}",
                                color = BlueOceanColors.TextMuted,
                                fontSize = 9.5.sp
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                text = if (mem.isPinned) "★" else "☆",
                                color = if (mem.isPinned) Color(0xFFFBBF24) else BlueOceanColors.TextMuted,
                                fontSize = 13.sp,
                                modifier = Modifier.clickable { onTogglePinMemory(mem.id) }
                            )
                            Text(
                                text = if (isEditing) "Cancel" else "Edit",
                                color = BlueOceanColors.StarlightCyan,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.clickable {
                                    if (isEditing) {
                                        editingId = null
                                    } else {
                                        editingId = mem.id
                                        editBuffer = mem.content
                                    }
                                }
                            )
                            Text(
                                text = "Del",
                                color = Color(0xFFF87171),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.clickable { onDeleteMemory(mem.id) }
                            )
                        }
                    }
                    Spacer(Modifier.height(5.dp))
                    if (isEditing) {
                        OutlinedTextField(
                            value = editBuffer,
                            onValueChange = { editBuffer = it },
                            minLines = 2,
                            maxLines = 4,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = BlueOceanColors.CeruleanGlow,
                                unfocusedBorderColor = BlueOceanColors.Hairline,
                                focusedTextColor = BlueOceanColors.TextPrimary,
                                unfocusedTextColor = BlueOceanColors.TextPrimary
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Spacer(Modifier.height(6.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(BlueOceanColors.CeruleanGlow)
                                .clickable {
                                    if (editBuffer.trim().length >= 3) {
                                        onUpdateMemory(mem.id, editBuffer.trim(), mem.category, mem.isPinned)
                                        editingId = null
                                    }
                                }
                                .padding(horizontal = 12.dp, vertical = 5.dp)
                        ) {
                            Text("Save Changes", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        }
                    } else {
                        Text(
                            text = mem.content,
                            color = BlueOceanColors.TextPrimary,
                            fontSize = 12.5.sp,
                            lineHeight = 17.sp
                        )
                    }
                }
            }
        }
    }

    if (memories.isNotEmpty()) {
        Spacer(Modifier.height(14.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(if (confirmClearAll) Color(0x55DC2626) else Color(0x22DC2626))
                .clickable {
                    if (confirmClearAll) {
                        onClearAllMemories()
                        confirmClearAll = false
                    } else {
                        confirmClearAll = true
                    }
                }
                .padding(vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (confirmClearAll) "Tap again to permanently clear all ${memories.size} memories" else "Clear All Memories",
                color = Color(0xFFFCA5A5),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun ModelsTabSection(
    activeModelId: String,
    installedModelIds: Set<String>,
    downloadProgress: ModelInstallProgress?,
    onSelectOrDownloadModel: (ModelSpec) -> Unit,
    onDeleteDownloadedModel: (ModelSpec) -> Unit,
    onImportLocalGguf: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("FLAGSHIP MODEL VAULT (4 CURATED)", color = BlueOceanColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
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
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (installed && !active) {
                    Text(
                        text = "Del",
                        color = Color(0xFFF87171),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0x22DC2626))
                            .clickable { onDeleteDownloadedModel(model) }
                            .padding(horizontal = 7.dp, vertical = 3.dp)
                    )
                }
                Text(
                    text = when {
                        active -> "ACTIVE"
                        installed -> "LOAD"
                        else -> "GET"
                    },
                    color = if (active) BlueOceanColors.StarlightCyan else BlueOceanColors.TextPrimary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }

    if (downloadProgress != null && downloadProgress.fraction < 1f) {
        Spacer(Modifier.height(8.dp))
        Text(downloadProgress.stage, color = BlueOceanColors.StarlightCyan, fontSize = 11.sp)
        Spacer(Modifier.height(4.dp))
        LinearProgressIndicator(
            progress = { downloadProgress.fraction },
            modifier = Modifier.fillMaxWidth().height(3.dp),
            color = BlueOceanColors.CeruleanGlow,
            trackColor = Color(0x331D4ED8)
        )
    }
}

@Composable
private fun TasksTabSection(
    threads: List<ThreadSummary>,
    tasks: List<AgentTaskRecord>,
    onOpenThread: (Long) -> Unit,
    onApproveTask: (Long) -> Unit,
    onDenyTask: (Long) -> Unit
) {
    if (threads.isNotEmpty()) {
        Text("SAVED THREADS", color = BlueOceanColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        for (t in threads.take(6)) {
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
        Spacer(Modifier.height(14.dp))
    }

    Text("AGENT SWARM & TASK BOARD", color = BlueOceanColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(8.dp))
    if (tasks.isEmpty()) {
        Text(
            text = "Try /swarm, /gauntlet, /plan, /goal, /learn, /schedule, or /calc in the ask bar.",
            color = BlueOceanColors.TextMuted,
            fontSize = 12.sp
        )
    } else {
        for (task in tasks.take(6)) {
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
}
