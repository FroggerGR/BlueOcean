package com.blueocean.ai.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.blueocean.ai.ui.motion.GyroParallax
import com.blueocean.ai.ui.motion.spatialTiltCard
import com.blueocean.ai.ui.theme.BlueOceanColors

/**
 * Floating sculpted 3D dark-glass Ask capsule hovering over the pelagic blue horizon glow,
 * with Image/Camera/Vault Attachment trigger, Voice-to-Text (Mic), Live Voice Call mode,
 * 3D Controls, and Send/Stop.
 */
@Composable
fun AskBarCapsule(
    text: String,
    isGenerating: Boolean,
    isListening: Boolean,
    gyroState: androidx.compose.runtime.State<GyroParallax>,
    onTextChange: (String) -> Unit,
    onToggleMic: () -> Unit,
    onStartVoiceCall: () -> Unit,
    onOpenControls: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    hasAttachment: Boolean = false,
    onToggleAttachMenu: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val haptics = LocalHapticFeedback.current
    val shape = RoundedCornerShape(26.dp)
    val canSend = text.isNotBlank() || hasAttachment

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .spatialTiltCard(gyroState = gyroState, depthMultiplier = 0.8f)
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color(0xE00F1E3A),
                        Color(0xE8071124)
                    )
                )
            )
            .border(
                width = 1.dp,
                brush = Brush.linearGradient(
                    listOf(
                        if (isListening || hasAttachment) BlueOceanColors.StarlightCyan else BlueOceanColors.SpecularCyanRim,
                        Color(0x221D4ED8)
                    )
                ),
                shape = shape
            )
            .padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Photo / Camera / Vault Doc Attachment button
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(if (hasAttachment) Color(0x550EA5E9) else Color(0x2238BDF8))
                .clickable {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onToggleAttachMenu()
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.AddPhotoAlternate,
                contentDescription = "Attach Photo, Camera, or Vault Document",
                tint = if (hasAttachment) Color.White else BlueOceanColors.StarlightCyan,
                modifier = Modifier.size(18.dp)
            )
        }

        // Input field
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart
        ) {
            if (text.isEmpty()) {
                Text(
                    text = when {
                        isListening -> "Listening…"
                        hasAttachment -> "Ask about this image…"
                        else -> "Ask BlueOcean…"
                    },
                    color = if (isListening || hasAttachment) BlueOceanColors.StarlightCyan else BlueOceanColors.TextMuted,
                    fontSize = 14.5.sp
                )
            }
            BasicTextField(
                value = text,
                onValueChange = onTextChange,
                textStyle = TextStyle(color = BlueOceanColors.TextPrimary, fontSize = 14.5.sp),
                cursorBrush = SolidColor(BlueOceanColors.StarlightCyan),
                singleLine = false,
                maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { if (canSend && !isGenerating) onSend() }),
                modifier = Modifier.fillMaxWidth()
            )
        }

        // Voice-to-Text (STT) button
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(if (isListening) Color(0x550EA5E9) else Color(0x2238BDF8))
                .clickable {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onToggleMic()
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Mic,
                contentDescription = if (isListening) "Stop Dictation" else "Voice to Text",
                tint = if (isListening) Color.White else BlueOceanColors.StarlightCyan,
                modifier = Modifier.size(17.dp)
            )
        }

        // Live Hands-Free Voice Call button
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(Color(0x221D4ED8))
                .clickable {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onStartVoiceCall()
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.GraphicEq,
                contentDescription = "Start Voice Call",
                tint = BlueOceanColors.StarlightCyan,
                modifier = Modifier.size(17.dp)
            )
        }

        // 3D Control Panel trigger
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(Color(0x2238BDF8))
                .clickable {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onOpenControls()
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Tune,
                contentDescription = "Open 3D Controls & Swarm",
                tint = BlueOceanColors.StarlightCyan,
                modifier = Modifier.size(17.dp)
            )
        }

        // Send / Stop pill
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(
                    Brush.linearGradient(
                        if (isGenerating) listOf(Color(0xFF0284C7), Color(0xFF1E3A8A))
                        else listOf(BlueOceanColors.PelagicSapphire, BlueOceanColors.CeruleanGlow)
                    )
                )
                .clickable {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    if (isGenerating) onStop() else if (canSend) onSend()
                },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (isGenerating) Icons.Rounded.Stop else Icons.AutoMirrored.Rounded.ArrowForward,
                contentDescription = if (isGenerating) "Stop" else "Send",
                tint = Color.White,
                modifier = Modifier.size(17.dp)
            )
        }
    }
}
