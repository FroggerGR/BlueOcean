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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.blueocean.ai.engine.InlineWidgetSpec

@Composable
fun InlineWidgetCard(
    widget: InlineWidgetSpec,
    modifier: Modifier = Modifier
) {
    val cardBg = Color(0xFF0E1B2A)
    val borderCol = Color(0xFF1F3B5C)
    val accentCol = Color(0xFF38BDF8)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(cardBg)
            .border(1.dp, borderCol, RoundedCornerShape(14.dp))
            .padding(14.dp)
    ) {
        Text(
            text = widget.title,
            color = accentCol,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold
        )
        Spacer(modifier = Modifier.height(10.dp))

        when (widget) {
            is InlineWidgetSpec.MetricGrid -> {
                widget.metrics.chunked(2).forEach { pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        pair.forEach { m ->
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFF13263B))
                                    .padding(10.dp)
                            ) {
                                Text(m.label, color = Color(0xFF94A3B8), fontSize = 11.sp)
                                Text(m.value, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                                if (m.delta.isNotBlank()) {
                                    Text(m.delta, color = accentCol, fontSize = 11.sp)
                                }
                            }
                        }
                        if (pair.size == 1) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
            is InlineWidgetSpec.BarComparison -> {
                val maxVal = (widget.bars.maxOfOrNull { it.value } ?: 1.0).coerceAtLeast(0.0001)
                widget.bars.forEach { bar ->
                    val frac = (bar.value / maxVal).toFloat().coerceIn(0.04f, 1f)
                    Column(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(bar.label, color = Color.White, fontSize = 12.sp)
                            Text(
                                bar.displayValue.ifBlank { "${bar.value}${if (widget.unit.isNotBlank()) " ${widget.unit}" else ""}" },
                                color = accentCol,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(Color(0xFF1E344D))
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(frac)
                                    .height(8.dp)
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(accentCol)
                            )
                        }
                    }
                }
            }
            is InlineWidgetSpec.TimelineSteps -> {
                widget.steps.forEach { step ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Text(
                            text = step.timeLabel,
                            color = accentCol,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.width(64.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(step.heading, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            if (step.detail.isNotBlank()) {
                                Text(step.detail, color = Color(0xFFCBD5E1), fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
            is InlineWidgetSpec.ActionChecklist -> {
                val checkedState = remember(widget.id) {
                    mutableStateMapOf<String, Boolean>().apply {
                        widget.items.forEach { put(it.id, it.checked) }
                    }
                }
                widget.items.forEach { item ->
                    val isChecked = checkedState[item.id] ?: false
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { checkedState[item.id] = !isChecked }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = isChecked,
                            onCheckedChange = { checkedState[item.id] = it }
                        )
                        Text(
                            text = item.text,
                            color = if (isChecked) Color(0xFF64748B) else Color.White,
                            fontSize = 13.sp
                        )
                    }
                }
            }
            is InlineWidgetSpec.MiniCalc -> {
                val clipboard = LocalClipboardManager.current
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(widget.expression, color = Color(0xFF94A3B8), fontSize = 12.sp)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = widget.result,
                            color = Color.White,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Text(
                        text = "Copy",
                        color = accentCol,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0x280EA5E9))
                            .clickable { clipboard.setText(AnnotatedString(widget.result)) }
                            .padding(horizontal = 9.dp, vertical = 5.dp)
                    )
                }
                if (widget.formulaNote.isNotBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(widget.formulaNote, color = accentCol, fontSize = 11.sp)
                }
            }
        }
    }
}
