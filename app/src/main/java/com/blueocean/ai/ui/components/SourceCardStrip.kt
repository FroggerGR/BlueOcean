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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.blueocean.ai.search.WebSource
import com.blueocean.ai.ui.motion.GyroParallax
import com.blueocean.ai.ui.motion.spatialTiltCard
import com.blueocean.ai.ui.theme.BlueOceanColors

/**
 * Horizontal row of floating obsidian-blue 3D glass source cards
 * showing multi-engine provenance (Bing Web, DuckDuckGo, Google News, Wikipedia, etc.).
 */
@Composable
fun SourceCardStrip(
    sources: List<WebSource>,
    gyroState: androidx.compose.runtime.State<GyroParallax>,
    onSelectSource: (WebSource) -> Unit,
    modifier: Modifier = Modifier
) {
    if (sources.isEmpty()) return
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        for (src in sources) {
            val shape = RoundedCornerShape(14.dp)
            Column(
                modifier = Modifier
                    .width(164.dp)
                    .spatialTiltCard(gyroState = gyroState, depthMultiplier = 1.0f, onClick = { onSelectSource(src) })
                    .clip(shape)
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color(0xCC112340),
                                BlueOceanColors.ObsidianGlass
                            )
                        )
                    )
                    .border(
                        width = 1.dp,
                        brush = Brush.verticalGradient(
                            listOf(
                                BlueOceanColors.SpecularCyanRim,
                                Color(0x1838BDF8)
                            )
                        ),
                        shape = shape
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "[${src.index}]",
                        color = BlueOceanColors.StarlightCyan,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = src.domain,
                        color = BlueOceanColors.TextSecondary,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = src.title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = BlueOceanColors.TextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = src.provider,
                    color = BlueOceanColors.StarlightCyan.copy(alpha = 0.72f),
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/**
 * Floating translucent 3D glass Citation Peek card hovering over prose.
 */
@Composable
fun CitationPrismPeek(
    source: WebSource,
    gyroState: androidx.compose.runtime.State<GyroParallax>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(18.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .spatialTiltCard(gyroState = gyroState, depthMultiplier = 1.5f, onClick = onDismiss)
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color(0xEE12284B),
                        Color(0xE8081427)
                    )
                )
            )
            .border(
                width = 1.dp,
                brush = Brush.linearGradient(
                    listOf(
                        BlueOceanColors.StarlightCyan.copy(alpha = 0.65f),
                        BlueOceanColors.PelagicSapphire.copy(alpha = 0.35f)
                    )
                ),
                shape = shape
            )
            .padding(16.dp)
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${source.domain} · ${source.provider}",
                    color = BlueOceanColors.StarlightCyan,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "[${source.index}] · Close",
                    color = BlueOceanColors.TextMuted,
                    fontSize = 11.sp,
                    modifier = Modifier.clickable { onDismiss() }
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = source.title,
                style = MaterialTheme.typography.titleMedium,
                color = BlueOceanColors.TextPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "“${source.snippet.ifBlank { source.fullText.take(220) }}”",
                style = MaterialTheme.typography.bodyMedium,
                color = BlueOceanColors.TextSecondary,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis
            )
            if (source.url.startsWith("http://") || source.url.startsWith("https://")) {
                val ctx = LocalContext.current
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    Text(
                        text = "Open in Browser ↗",
                        color = BlueOceanColors.CeruleanGlow,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0x280EA5E9))
                            .border(1.dp, Color(0x5538BDF8), RoundedCornerShape(8.dp))
                            .clickable {
                                runCatching {
                                    ctx.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse(source.url))
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }
        }
    }
}
