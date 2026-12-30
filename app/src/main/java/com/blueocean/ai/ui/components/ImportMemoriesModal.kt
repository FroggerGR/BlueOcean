package com.blueocean.ai.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.blueocean.ai.data.MemoryManager
import com.blueocean.ai.data.UserMemory
import com.blueocean.ai.data.ParsedImportMemory
import com.blueocean.ai.ui.theme.BlueOceanColors

/**
 * Gemini / ChatGPT-style "Import Memories from Another AI" modal:
 * 1. One-tap copy of the standardized export prompt to paste into ChatGPT, Gemini, Claude, or Grok.
 * 2. Paste area that deterministically parses categorized bullet points in real time.
 * 3. Review checklist with duplicate detection and batch import.
 */
@Composable
fun ImportMemoriesModal(
    existingMemories: List<UserMemory>,
    prefillText: String,
    onImport: (List<ParsedImportMemory>) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var pasteText by remember(prefillText) { mutableStateOf(prefillText) }
    var copiedPrompt by remember { mutableStateOf(false) }

    val parsedItems = remember(pasteText, existingMemories) {
        MemoryManager.parseImportedMemories(pasteText, existingMemories)
    }
    val checkedMap = remember { mutableStateMapOf<Int, Boolean>() }
    LaunchedEffect(parsedItems) {
        checkedMap.clear()
        parsedItems.indices.forEach { idx -> checkedMap[idx] = true }
    }

    val selectedItems = parsedItems.filterIndexed { idx, _ -> checkedMap[idx] != false }
    val panelShape = RoundedCornerShape(22.dp)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 24.dp)
            .clip(panelShape)
            .background(Brush.verticalGradient(listOf(Color(0xF2102242), Color(0xF2061022))))
            .border(1.dp, BlueOceanColors.StarlightCyan.copy(alpha = 0.55f), panelShape)
            .padding(18.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("IMPORT MEMORIES", color = BlueOceanColors.StarlightCyan, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Text("Bring your context from ChatGPT, Gemini, or Claude", color = BlueOceanColors.TextSecondary, fontSize = 11.5.sp)
            }
            Text(
                text = "Close",
                color = BlueOceanColors.TextSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0x2264748B))
                    .clickable { onDismiss() }
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            )
        }

        Spacer(Modifier.height(14.dp))

        // Step 1: Copy export prompt
        Text("STEP 1 · ASK YOUR OTHER AI", color = BlueOceanColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0x55040B18))
                .border(1.dp, BlueOceanColors.Hairline, RoundedCornerShape(12.dp))
                .padding(10.dp)
        ) {
            Text(
                text = MemoryManager.EXPORT_FROM_OTHER_AI_PROMPT,
                color = BlueOceanColors.TextSecondary,
                fontSize = 11.sp,
                lineHeight = 15.sp
            )
            Spacer(Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (copiedPrompt) Color(0x3310B981) else Color(0x330EA5E9))
                    .clickable {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Export Memories Prompt", MemoryManager.EXPORT_FROM_OTHER_AI_PROMPT))
                        copiedPrompt = true
                    }
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(
                    text = if (copiedPrompt) "Copied Prompt ✓" else "Copy Export Prompt",
                    color = if (copiedPrompt) Color(0xFF34D399) else BlueOceanColors.StarlightCyan,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Spacer(Modifier.height(14.dp))

        // Step 2: Paste output
        Text("STEP 2 · PASTE RESPONSE BELOW", color = BlueOceanColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = pasteText,
            onValueChange = { pasteText = it },
            placeholder = {
                Text(
                    "Paste bullet points or your other AI's memory summary here…",
                    fontSize = 12.sp,
                    color = BlueOceanColors.TextMuted
                )
            },
            minLines = 4,
            maxLines = 8,
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = BlueOceanColors.CeruleanGlow,
                unfocusedBorderColor = BlueOceanColors.Hairline,
                focusedTextColor = BlueOceanColors.TextPrimary,
                unfocusedTextColor = BlueOceanColors.TextPrimary
            ),
            modifier = Modifier.fillMaxWidth()
        )

        if (parsedItems.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            Text(
                text = "STEP 3 · REVIEW (${selectedItems.size}/${parsedItems.size} SELECTED)",
                color = BlueOceanColors.StarlightCyan,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(6.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                parsedItems.forEachIndexed { idx, item ->
                    val isChecked = checkedMap[idx] != false
                    val isDup = item.isDuplicate
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0x55040B18))
                            .border(1.dp, BlueOceanColors.Hairline, RoundedCornerShape(10.dp))
                            .clickable { checkedMap[idx] = !isChecked }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = isChecked,
                            onCheckedChange = { checkedMap[idx] = it },
                            colors = CheckboxDefaults.colors(
                                checkedColor = BlueOceanColors.CeruleanGlow,
                                uncheckedColor = BlueOceanColors.TextMuted
                            )
                        )
                        Spacer(Modifier.width(4.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = item.category.uppercase(),
                                    color = BlueOceanColors.StarlightCyan,
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                if (isDup) {
                                    Text(
                                        text = "UPDATES EXISTING",
                                        color = Color(0xFFFBBF24),
                                        fontSize = 9.5.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                            Text(
                                text = item.content,
                                color = BlueOceanColors.TextPrimary,
                                fontSize = 12.sp,
                                lineHeight = 16.sp
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0x3364748B))
                    .clickable { onDismiss() }
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("Cancel", color = BlueOceanColors.TextSecondary, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
            }
            Box(
                modifier = Modifier
                    .weight(1.6f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        if (selectedItems.isNotEmpty()) Brush.horizontalGradient(
                            listOf(BlueOceanColors.PelagicSapphire, BlueOceanColors.CeruleanGlow)
                        ) else Brush.horizontalGradient(listOf(Color(0x331E293B), Color(0x331E293B)))
                    )
                    .clickable(enabled = selectedItems.isNotEmpty()) { onImport(selectedItems) }
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (selectedItems.isNotEmpty()) "Import ${selectedItems.size} Memories" else "Paste text to import",
                    color = if (selectedItems.isNotEmpty()) Color.White else BlueOceanColors.TextMuted,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}
