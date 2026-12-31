package com.blueocean.ai.ui.components

import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.text.ClickableText
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.blueocean.ai.search.HtmlContentExtractor
import com.blueocean.ai.search.WebPhoto
import com.blueocean.ai.search.WebSource
import com.blueocean.ai.ui.motion.GyroParallax
import com.blueocean.ai.ui.theme.BlueOceanColors

sealed class MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock()
    data class Paragraph(val text: String) : MarkdownBlock()
    data class BulletList(val items: List<String>) : MarkdownBlock()
    data class NumberedList(val items: List<Pair<String, String>>) : MarkdownBlock()
    data class BlockQuote(val text: String) : MarkdownBlock()
    data class CodeBlock(val language: String, val code: String) : MarkdownBlock()
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MarkdownBlock()
    data class InlineImage(val alt: String, val url: String) : MarkdownBlock()
    data object Divider : MarkdownBlock()
}

/**
 * Pure Kotlin block-level Markdown + inline-image + streaming-tag sanitizer.
 * Handles headings, bold/italic/inline-code, links, grouped citations [1, 2],
 * fenced code blocks, Markdown tables, bullet/numbered lists, blockquotes, and ![alt](url).
 */
object MarkdownBlockParser {
    private val UNCLOSED_STREAM_TAG_REGEX = Regex(
        """(?:<(?:blueocean_widget|blueocean_canvas|blueocean_file|tool_call|think)\b|<\|\s*(?:channel>thought|tool_call))[\s\S]*$""",
        setOf(RegexOption.IGNORE_CASE)
    )
    private val IMAGE_LINE_REGEX = Regex("""^\s*!\[([^\]]*)]\((https://[^\s)]+)\)\s*$""")
    private val HEADING_REGEX = Regex("""^(#{1,4})\s+(.+)$""")
    private val BULLET_REGEX = Regex("""^\s*[-*•]\s+(.+)$""")
    private val NUMBERED_REGEX = Regex("""^\s*(\d+[.)])\s+(.+)$""")
    private val TABLE_SEP_REGEX = Regex("""^\s*\|?[\s:-]+\|[\s|:-]*$""")

    fun sanitizeForDisplay(raw: String): String {
        val withoutClosed = raw
            .replace(Regex("<think\\b[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<blueocean_file\\b[\\s\\S]*?</blueocean_file>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<blueocean_canvas\\b[\\s\\S]*?</blueocean_canvas>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<tool_call\\b[\\s\\S]*?</tool_call>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<\\|tool_call>[\\s\\S]*?<tool_call\\|>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("<\\|channel>thought\\b[\\s\\S]*?<channel\\|>", RegexOption.IGNORE_CASE), "")
        return UNCLOSED_STREAM_TAG_REGEX.replace(withoutClosed, "")
            .replace(Regex("(?:<\\|turn>(?:user|model|system|assistant)?\\b|<turn\\|>|<\\|think\\|>|<channel\\|>)", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    fun parse(rawInput: String): List<MarkdownBlock> {
        val text = sanitizeForDisplay(rawInput)
        if (text.isBlank()) return emptyList()

        val lines = text.lines()
        val blocks = mutableListOf<MarkdownBlock>()
        var i = 0

        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()

            if (trimmed.isEmpty()) {
                i++
                continue
            }

            // Fenced code block ```lang
            if (trimmed.startsWith("```")) {
                val lang = trimmed.removePrefix("```").trim()
                val codeLines = mutableListOf<String>()
                i++
                while (i < lines.size && !lines[i].trim().startsWith("```")) {
                    codeLines += lines[i]
                    i++
                }
                if (i < lines.size) i++ // consume closing ```
                blocks += MarkdownBlock.CodeBlock(lang, codeLines.joinToString("\n").trimEnd())
                continue
            }

            // Horizontal divider
            if (trimmed == "---" || trimmed == "***" || trimmed == "___") {
                blocks += MarkdownBlock.Divider
                i++
                continue
            }

            // Standalone Markdown image ![alt](https://...)
            val imgMatch = IMAGE_LINE_REGEX.matchEntire(line)
            if (imgMatch != null) {
                blocks += MarkdownBlock.InlineImage(
                    alt = imgMatch.groupValues[1].trim(),
                    url = imgMatch.groupValues[2].trim()
                )
                i++
                continue
            }

            // Heading
            val headingMatch = HEADING_REGEX.matchEntire(trimmed)
            if (headingMatch != null) {
                blocks += MarkdownBlock.Heading(
                    level = headingMatch.groupValues[1].length.coerceIn(1, 3),
                    text = headingMatch.groupValues[2].trim()
                )
                i++
                continue
            }

            // Markdown table: header row + separator row
            if (trimmed.contains('|') && i + 1 < lines.size && TABLE_SEP_REGEX.matches(lines[i + 1])) {
                val headers = splitTableRow(trimmed)
                i += 2
                val rows = mutableListOf<List<String>>()
                while (i < lines.size && lines[i].trim().contains('|')) {
                    val row = splitTableRow(lines[i].trim())
                    if (row.isNotEmpty()) rows += row
                    i++
                }
                if (headers.isNotEmpty()) {
                    blocks += MarkdownBlock.Table(headers, rows)
                }
                continue
            }

            // Blockquote
            if (trimmed.startsWith(">")) {
                val quoteLines = mutableListOf<String>()
                while (i < lines.size && lines[i].trim().startsWith(">")) {
                    quoteLines += lines[i].trim().removePrefix(">").trim()
                    i++
                }
                blocks += MarkdownBlock.BlockQuote(quoteLines.joinToString("\n"))
                continue
            }

            // Bullet list
            if (BULLET_REGEX.matches(line)) {
                val items = mutableListOf<String>()
                while (i < lines.size) {
                    val m = BULLET_REGEX.matchEntire(lines[i]) ?: break
                    items += m.groupValues[1].trim()
                    i++
                }
                blocks += MarkdownBlock.BulletList(items)
                continue
            }

            // Numbered list
            if (NUMBERED_REGEX.matches(line)) {
                val items = mutableListOf<Pair<String, String>>()
                while (i < lines.size) {
                    val m = NUMBERED_REGEX.matchEntire(lines[i]) ?: break
                    items += (m.groupValues[1] to m.groupValues[2].trim())
                    i++
                }
                blocks += MarkdownBlock.NumberedList(items)
                continue
            }

            // Paragraph (collect consecutive plain lines)
            val paraLines = mutableListOf<String>()
            while (i < lines.size) {
                val cur = lines[i]
                val curTrim = cur.trim()
                if (curTrim.isEmpty() ||
                    curTrim.startsWith("```") ||
                    curTrim.startsWith(">") ||
                    curTrim == "---" || curTrim == "***" ||
                    HEADING_REGEX.matches(curTrim) ||
                    BULLET_REGEX.matches(cur) ||
                    NUMBERED_REGEX.matches(cur) ||
                    IMAGE_LINE_REGEX.matches(cur) ||
                    (curTrim.contains('|') && i + 1 < lines.size && TABLE_SEP_REGEX.matches(lines[i + 1]))
                ) {
                    break
                }
                paraLines += cur
                i++
            }
            if (paraLines.isNotEmpty()) {
                blocks += MarkdownBlock.Paragraph(paraLines.joinToString("\n"))
            }
        }
        return blocks
    }

    private fun splitTableRow(line: String): List<String> {
        val stripped = line.trim().removePrefix("|").removeSuffix("|")
        return stripped.split('|').map { it.trim() }.filter { it.isNotEmpty() || stripped.contains("||") }
    }
}

private val INLINE_TOKEN_REGEX = Regex(
    """(\*\*[^*\n]+?\*\*)|(`[^`\n]+?`)|(\*[^*\n]+?\*)|(\[([^\]]+)]\((https?://[^\s)]+)\))|(\[(\d{1,2}(?:\s*,\s*\d{1,2})*)])"""
)

@Composable
fun RichMarkdownAnswer(
    text: String,
    sources: List<WebSource>,
    gyro: GyroParallax,
    onSelectSource: (WebSource) -> Unit,
    onTapPhoto: (WebPhoto) -> Unit,
    modifier: Modifier = Modifier
) {
    val blocks = remember(text) { MarkdownBlockParser.parse(text) }
    val clipboard = LocalClipboardManager.current

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        blocks.forEach { block ->
            when (block) {
                is MarkdownBlock.Heading -> {
                    val fontSize = when (block.level) {
                        1 -> 18.sp
                        2 -> 16.sp
                        else -> 14.5.sp
                    }
                    InlineFormattedText(
                        text = block.text,
                        sources = sources,
                        onSelectSource = onSelectSource,
                        baseStyle = MaterialTheme.typography.titleMedium.copy(
                            color = BlueOceanColors.TextPrimary,
                            fontSize = fontSize,
                            fontWeight = FontWeight.Bold
                        )
                    )
                }
                is MarkdownBlock.Paragraph -> {
                    InlineFormattedText(
                        text = block.text,
                        sources = sources,
                        onSelectSource = onSelectSource
                    )
                }
                is MarkdownBlock.BulletList -> {
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        block.items.forEach { item ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.Top
                            ) {
                                Text(
                                    text = "•",
                                    color = BlueOceanColors.CeruleanGlow,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(end = 8.dp, top = 1.dp)
                                )
                                Box(modifier = Modifier.weight(1f)) {
                                    InlineFormattedText(
                                        text = item,
                                        sources = sources,
                                        onSelectSource = onSelectSource
                                    )
                                }
                            }
                        }
                    }
                }
                is MarkdownBlock.NumberedList -> {
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        block.items.forEach { (num, item) ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.Top
                            ) {
                                Text(
                                    text = num,
                                    color = BlueOceanColors.StarlightCyan,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(end = 8.dp, top = 2.dp)
                                )
                                Box(modifier = Modifier.weight(1f)) {
                                    InlineFormattedText(
                                        text = item,
                                        sources = sources,
                                        onSelectSource = onSelectSource
                                    )
                                }
                            }
                        }
                    }
                }
                is MarkdownBlock.BlockQuote -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0x660B1D36))
                            .padding(vertical = 8.dp, horizontal = 10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .width(3.dp)
                                .height(24.dp)
                                .background(BlueOceanColors.CeruleanGlow, RoundedCornerShape(2.dp))
                        )
                        Spacer(Modifier.width(10.dp))
                        Box(modifier = Modifier.weight(1f)) {
                            InlineFormattedText(
                                text = block.text,
                                sources = sources,
                                onSelectSource = onSelectSource,
                                baseStyle = MaterialTheme.typography.bodyMedium.copy(
                                    color = BlueOceanColors.TextSecondary,
                                    fontStyle = FontStyle.Italic
                                )
                            )
                        }
                    }
                }
                is MarkdownBlock.CodeBlock -> {
                    val shape = RoundedCornerShape(12.dp)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(Color(0xFF050C18))
                            .border(1.dp, Color(0xFF1B3454), shape)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF0A172B))
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = block.language.ifBlank { "code" }.uppercase(),
                                color = BlueOceanColors.StarlightCyan,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFamily = FontFamily.Monospace
                            )
                            Text(
                                text = "Copy",
                                color = BlueOceanColors.CeruleanGlow,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color(0x220EA5E9))
                                    .clickable { clipboard.setText(AnnotatedString(block.code)) }
                                    .padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(12.dp)
                        ) {
                            Text(
                                text = block.code,
                                color = Color(0xFFBAE6FD),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 17.sp
                            )
                        }
                    }
                }
                is MarkdownBlock.Table -> {
                    val shape = RoundedCornerShape(10.dp)
                    val colWidths = block.headers.indices.map { cIdx ->
                        val hLen = block.headers[cIdx].replace("**", "").length
                        val maxCell = block.rows.maxOfOrNull { it.getOrNull(cIdx).orEmpty().replace("**", "").length } ?: 0
                        val best = maxOf(hLen, maxCell)
                        when {
                            best <= 6 -> 84.dp
                            best <= 14 -> 118.dp
                            best <= 24 -> 156.dp
                            else -> 196.dp
                        }
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(Color(0xFF081426))
                            .border(1.dp, Color(0xFF1B3454), shape)
                            .horizontalScroll(rememberScrollState())
                    ) {
                        Row(
                            modifier = Modifier
                                .background(Color(0xFF0E213C))
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            block.headers.forEachIndexed { cIdx, header ->
                                Text(
                                    text = header.replace("**", ""),
                                    color = BlueOceanColors.StarlightCyan,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.width(colWidths[cIdx])
                                )
                            }
                        }
                        block.rows.forEachIndexed { rIdx, row ->
                            Row(
                                modifier = Modifier
                                    .background(if (rIdx % 2 == 0) Color.Transparent else Color(0x330F2644))
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                block.headers.indices.forEach { cIdx ->
                                    val cell = row.getOrNull(cIdx).orEmpty().replace("**", "")
                                    Text(
                                        text = cell,
                                        color = BlueOceanColors.TextPrimary,
                                        fontSize = 12.sp,
                                        modifier = Modifier.width(colWidths[cIdx])
                                    )
                                }
                            }
                        }
                    }
                }
                is MarkdownBlock.InlineImage -> {
                    val domain = HtmlContentExtractor.extractDomain(block.url)
                    val photo = WebPhoto(
                        imageUrl = block.url,
                        caption = block.alt.ifBlank { domain },
                        sourceDomain = domain,
                        sourceUrl = block.url
                    )
                    OnlinePhotoCard(
                        photo = photo,
                        gyro = gyro,
                        onTapPhoto = onTapPhoto
                    )
                }
                is MarkdownBlock.Divider -> {
                    HorizontalDivider(color = Color(0x3338BDF8), thickness = 1.dp)
                }
            }
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun InlineFormattedText(
    text: String,
    sources: List<WebSource>,
    onSelectSource: (WebSource) -> Unit,
    baseStyle: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyLarge.copy(
        color = BlueOceanColors.TextPrimary
    )
) {
    val context = LocalContext.current
    val annotated = remember(text, sources) {
        buildAnnotatedString {
            var cursor = 0
            for (m in INLINE_TOKEN_REGEX.findAll(text)) {
                if (m.range.first > cursor) {
                    append(text.substring(cursor, m.range.first))
                }
                val bold = m.groups[1]?.value
                val code = m.groups[2]?.value
                val italic = m.groups[3]?.value
                val linkLabel = m.groups[5]?.value
                val linkUrl = m.groups[6]?.value
                val citeGroup = m.groups[8]?.value

                when {
                    bold != null -> {
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = BlueOceanColors.TextPrimary)) {
                            append(bold.removeSurrounding("**"))
                        }
                    }
                    code != null -> {
                        withStyle(
                            SpanStyle(
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFF7DD3FC),
                                background = Color(0x440EA5E9),
                                fontSize = 13.sp
                            )
                        ) {
                            append(" ${code.removeSurrounding("`")} ")
                        }
                    }
                    italic != null -> {
                        withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                            append(italic.removeSurrounding("*"))
                        }
                    }
                    linkLabel != null && linkUrl != null -> {
                        pushStringAnnotation(tag = "URL", annotation = linkUrl)
                        withStyle(SpanStyle(color = BlueOceanColors.CeruleanGlow, fontWeight = FontWeight.Medium)) {
                            append(linkLabel)
                        }
                        pop()
                    }
                    citeGroup != null -> {
                        val nums = citeGroup.split(',').mapNotNull { it.trim().toIntOrNull() }
                        nums.forEachIndexed { idx, num ->
                            if (idx > 0) append(" ")
                            val exists = sources.any { it.index == num }
                            if (exists) {
                                pushStringAnnotation(tag = "CITE", annotation = num.toString())
                                withStyle(
                                    SpanStyle(
                                        color = BlueOceanColors.StarlightCyan,
                                        background = Color(0x330EA5E9),
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 12.sp
                                    )
                                ) {
                                    append(" [$num] ")
                                }
                                pop()
                            } else {
                                append("[$num]")
                            }
                        }
                    }
                }
                cursor = m.range.last + 1
            }
            if (cursor < text.length) {
                append(text.substring(cursor))
            }
        }
    }

    ClickableText(
        text = annotated,
        style = baseStyle,
        onClick = { offset ->
            annotated.getStringAnnotations(tag = "CITE", start = offset, end = offset)
                .firstOrNull()
                ?.let { ann ->
                    val idx = ann.item.toIntOrNull() ?: return@let
                    sources.firstOrNull { it.index == idx }?.let(onSelectSource)
                    return@ClickableText
                }
            annotated.getStringAnnotations(tag = "URL", start = offset, end = offset)
                .firstOrNull()
                ?.let { ann ->
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(ann.item))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }
        }
    )
}
