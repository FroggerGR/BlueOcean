package com.blueocean.ai.engine

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

data class GeneratedArtifact(
    val fileName: String,
    val relativePath: String,
    val mimeType: String,
    val sizeBytes: Long
) {
    val extensionLabel: String
        get() = fileName.substringAfterLast('.', "FILE").uppercase().take(5)

    val formattedSize: String
        get() = when {
            sizeBytes >= 1_048_576L -> String.format("%.1f MB", sizeBytes / 1_048_576.0)
            sizeBytes >= 1024L -> String.format("%.1f KB", sizeBytes / 1024.0)
            else -> "$sizeBytes B"
        }
}

data class ArtifactExtractionResult(
    val displayProse: String,
    val artifacts: List<GeneratedArtifact>
)

data class ParsedFileSpec(
    val fileName: String,
    val content: String
)

/**
 * Background file-creation engine for BlueOcean.
 * Parses <blueocean_file name="...">...</blueocean_file> tags (plus smart fenced-code fallback
 * when the user explicitly requests a file), writes real files (including native multi-page PDFs),
 * and exposes 1-tap Save to Downloads (MediaStore) and Open (FileProvider).
 */
object FileArtifactEngine {

    private val tagRegex = Regex(
        "<blueocean_file\\s+name=\"([^\"]+)\"\\s*>([\\s\\S]*?)</blueocean_file>",
        RegexOption.IGNORE_CASE
    )
    private val codeFenceRegex = Regex("```([a-zA-Z0-9_+.-]*)\\s*\\n([\\s\\S]*?)```")
    private val fileIntentRegex = Regex(
        "\\b(create|make|generate|build|write|export|save|produce)\\b.{0,40}\\b(file|pdf|html|webpage|website|csv|json|markdown|md|script|python|py|txt|text|report|document|code|xml|yaml|sql|sh)\\b",
        RegexOption.IGNORE_CASE
    )

    fun parseSpecs(rawText: String, userPrompt: String, isTaskMode: Boolean): Pair<String, List<ParsedFileSpec>> {
        val specs = mutableListOf<ParsedFileSpec>()
        var prose = tagRegex.replace(rawText) { m ->
            val rawName = sanitizeFileName(m.groupValues[1])
            val content = m.groupValues[2].trim()
            if (content.isNotEmpty()) {
                specs += ParsedFileSpec(rawName, content)
            }
            ""
        }.trim()

        // Smart fallback: if user asked for a file (or Task mode with explicit file intent)
        // and the small model used a fenced code block instead of <blueocean_file>, materialize it.
        if (specs.isEmpty() && (fileIntentRegex.containsMatchIn(userPrompt) || (isTaskMode && codeFenceRegex.containsMatchIn(rawText)))) {
            val matches = codeFenceRegex.findAll(rawText).toList()
            if (matches.isNotEmpty()) {
                matches.forEachIndexed { idx, m ->
                    val lang = m.groupValues[1].trim().lowercase()
                    val code = m.groupValues[2].trim()
                    if (code.length >= 16) {
                        val ext = inferExtension(lang, userPrompt)
                        val base = inferBaseName(userPrompt, idx)
                        specs += ParsedFileSpec(sanitizeFileName("$base.$ext"), code)
                    }
                }
                if (specs.isNotEmpty()) {
                    prose = codeFenceRegex.replace(rawText, "").trim()
                    if (prose.isBlank()) {
                        prose = "Generated ${specs.joinToString(", ") { it.fileName }} ready to download below."
                    }
                }
            } else if (userPrompt.contains("pdf", ignoreCase = true) && rawText.length > 80) {
                val base = inferBaseName(userPrompt, 0)
                specs += ParsedFileSpec(sanitizeFileName("$base.pdf"), rawText.trim())
            }
        }

        if (specs.isNotEmpty() && prose.isBlank()) {
            prose = "Created ${specs.joinToString(", ") { it.fileName }}."
        }
        return prose to specs
    }

    fun extractAndMaterialize(
        context: Context,
        rawText: String,
        userPrompt: String,
        isTaskMode: Boolean
    ): ArtifactExtractionResult {
        val (prose, specs) = parseSpecs(rawText, userPrompt, isTaskMode)
        if (specs.isEmpty()) return ArtifactExtractionResult(prose, emptyList())

        val dir = File(context.filesDir, "artifacts").apply { if (!exists()) mkdirs() }
        val stamp = System.currentTimeMillis()
        val materialized = specs.mapIndexedNotNull { idx, spec ->
            runCatching {
                val safeName = spec.fileName
                val storedName = "${stamp}_${idx}_$safeName"
                val outFile = File(dir, storedName)
                if (safeName.endsWith(".pdf", ignoreCase = true)) {
                    writeSimplePdf(outFile, safeName.removeSuffix(".pdf"), spec.content)
                } else {
                    outFile.writeText(spec.content, Charsets.UTF_8)
                }
                GeneratedArtifact(
                    fileName = safeName,
                    relativePath = "artifacts/$storedName",
                    mimeType = mimeTypeFor(safeName),
                    sizeBytes = outFile.length()
                )
            }.getOrNull()
        }
        return ArtifactExtractionResult(prose, materialized)
    }

    fun resolveFile(context: Context, artifact: GeneratedArtifact): File =
        File(context.filesDir, artifact.relativePath)

    fun isTextPreviewable(artifact: GeneratedArtifact): Boolean =
        artifact.mimeType.startsWith("text/") ||
            artifact.mimeType in setOf("application/json", "application/javascript", "application/xml")

    fun readPreviewText(
        context: Context,
        artifact: GeneratedArtifact,
        maxChars: Int = 6000
    ): String {
        if (artifact.mimeType == "application/pdf" || artifact.fileName.endsWith(".pdf", ignoreCase = true)) {
            return "PDF document (${artifact.formattedSize}) — tap Open or Save to view."
        }
        val file = resolveFile(context, artifact)
        if (!file.exists()) return "File preview unavailable."
        return runCatching {
            file.bufferedReader(Charsets.UTF_8).use { reader ->
                val buf = CharArray(maxChars + 1)
                val read = reader.read(buf, 0, maxChars + 1)
                if (read <= 0) ""
                else if (read > maxChars) String(buf, 0, maxChars) + "\n… (truncated — tap Save or Open for full file)"
                else String(buf, 0, read)
            }
        }.getOrDefault("Unable to preview ${artifact.fileName}.")
    }

    fun saveToDownloads(context: Context, artifact: GeneratedArtifact): Result<String> = runCatching {
        val src = resolveFile(context, artifact)
        require(src.exists()) { "Generated file no longer exists" }

        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, artifact.fileName)
            put(MediaStore.Downloads.MIME_TYPE, artifact.mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/BlueOcean")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("Could not create entry in Downloads")
        resolver.openOutputStream(uri)?.use { out ->
            src.inputStream().use { input -> input.copyTo(out) }
        } ?: error("Could not open Downloads stream")
        values.clear()
        values.put(MediaStore.Downloads.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        "Saved to Downloads/BlueOcean/${artifact.fileName}"
    }

    fun openArtifact(context: Context, artifact: GeneratedArtifact): Result<Unit> = runCatching {
        val file = resolveFile(context, artifact)
        require(file.exists()) { "File not found" }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, artifact.mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(Intent.createChooser(intent, "Open ${artifact.fileName}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun toJson(artifacts: List<GeneratedArtifact>): String {
        val arr = JSONArray()
        for (a in artifacts) {
            arr.put(
                JSONObject().apply {
                    put("fileName", a.fileName)
                    put("relativePath", a.relativePath)
                    put("mimeType", a.mimeType)
                    put("sizeBytes", a.sizeBytes)
                }
            )
        }
        return arr.toString()
    }

    fun fromJson(json: String): List<GeneratedArtifact> = runCatching {
        val arr = JSONArray(json)
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                add(
                    GeneratedArtifact(
                        fileName = o.optString("fileName", "file.txt"),
                        relativePath = o.optString("relativePath", ""),
                        mimeType = o.optString("mimeType", "text/plain"),
                        sizeBytes = o.optLong("sizeBytes", 0L)
                    )
                )
            }
        }
    }.getOrDefault(emptyList())

    private fun writeSimplePdf(outFile: File, title: String, content: String) {
        val doc = PdfDocument()
        val pageWidth = 595
        val pageHeight = 842
        val margin = 44f
        val maxWidth = pageWidth - margin * 2

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(12, 36, 74)
            textSize = 18f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(28, 34, 46)
            textSize = 11f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        }
        val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(110, 125, 145)
            textSize = 9f
        }

        val lines = mutableListOf<String>()
        for (rawLine in content.lines()) {
            if (rawLine.isBlank()) {
                lines += ""
                continue
            }
            var remaining = rawLine
            while (remaining.isNotEmpty()) {
                val count = bodyPaint.breakText(remaining, true, maxWidth, null)
                if (count <= 0) break
                val splitAt = if (count < remaining.length) {
                    val lastSpace = remaining.lastIndexOf(' ', count)
                    if (lastSpace > count / 2) lastSpace else count
                } else count
                lines += remaining.substring(0, splitAt).trimEnd()
                remaining = remaining.substring(splitAt).trimStart()
            }
        }

        var pageNum = 1
        var lineIdx = 0
        while (lineIdx < lines.size || pageNum == 1) {
            val pageInfo = PdfDocument.PageInfo.Builder(pageWidth, pageHeight, pageNum).create()
            val page = doc.startPage(pageInfo)
            val canvas = page.canvas
            canvas.drawColor(Color.WHITE)

            var y = margin + 16f
            if (pageNum == 1) {
                canvas.drawText(title.replace('_', ' ').take(60), margin, y, titlePaint)
                y += 28f
            }
            while (lineIdx < lines.size && y < pageHeight - margin - 20f) {
                canvas.drawText(lines[lineIdx], margin, y, bodyPaint)
                y += 16f
                lineIdx++
            }
            canvas.drawText("Generated by BlueOcean · Page $pageNum", margin, pageHeight - 24f, footerPaint)
            doc.finishPage(page)
            pageNum++
            if (lineIdx >= lines.size) break
        }

        FileOutputStream(outFile).use { fos -> doc.writeTo(fos) }
        doc.close()
    }

    fun sanitizeFileName(raw: String): String {
        val base = raw.trim().substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .trim('_')
        return if (base.isBlank()) "blueocean_output.txt"
        else if (!base.contains('.')) "$base.txt"
        else base.take(80)
    }

    private fun inferExtension(lang: String, prompt: String): String = when (lang) {
        "python", "py" -> "py"
        "html", "htm" -> "html"
        "javascript", "js" -> "js"
        "typescript", "ts" -> "ts"
        "kotlin", "kt" -> "kt"
        "java" -> "java"
        "json" -> "json"
        "csv" -> "csv"
        "markdown", "md" -> "md"
        "sql" -> "sql"
        "bash", "sh", "shell" -> "sh"
        "xml" -> "xml"
        "yaml", "yml" -> "yaml"
        "css" -> "css"
        else -> when {
            prompt.contains("pdf", ignoreCase = true) -> "pdf"
            prompt.contains("html", ignoreCase = true) || prompt.contains("webpage", ignoreCase = true) -> "html"
            prompt.contains("csv", ignoreCase = true) -> "csv"
            prompt.contains("json", ignoreCase = true) -> "json"
            prompt.contains("python", ignoreCase = true) -> "py"
            prompt.contains("markdown", ignoreCase = true) -> "md"
            else -> "txt"
        }
    }

    private fun inferBaseName(prompt: String, index: Int): String {
        val words = prompt.lowercase()
            .replace(Regex("[^a-z0-9 ]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 3 && it !in setOf("create", "make", "generate", "build", "write", "file", "about", "with", "that", "this", "for", "the", "and") }
            .take(3)
        val stem = if (words.isNotEmpty()) words.joinToString("_") else "blueocean_file"
        return if (index == 0) stem else "${stem}_${index + 1}"
    }

    fun mimeTypeFor(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
        "pdf" -> "application/pdf"
        "html", "htm" -> "text/html"
        "csv" -> "text/csv"
        "json" -> "application/json"
        "md" -> "text/markdown"
        "py" -> "text/x-python"
        "js" -> "application/javascript"
        "xml" -> "application/xml"
        else -> "text/plain"
    }

    fun writeSingleArtifact(context: Context, fileName: String, content: String): GeneratedArtifact {
        val dir = File(context.filesDir, "artifacts").apply { mkdirs() }
        val safeName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "blueocean-canvas.html" }
        val outFile = File(dir, safeName)
        outFile.writeText(content, Charsets.UTF_8)
        return GeneratedArtifact(
            fileName = safeName,
            mimeType = mimeTypeFor(safeName),
            sizeBytes = outFile.length(),
            relativePath = "artifacts/$safeName"
        )
    }

}
