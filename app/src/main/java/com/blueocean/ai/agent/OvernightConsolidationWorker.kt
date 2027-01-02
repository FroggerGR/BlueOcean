package com.blueocean.ai.agent

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.blueocean.ai.assistant.DeviceToolsEngine
import com.blueocean.ai.data.BlueOceanDb
import com.blueocean.ai.data.MemoryManager
import com.blueocean.ai.data.MemorySaveOutcome
import com.blueocean.ai.engine.BlueOceanCoreRuntime
import com.blueocean.ai.engine.PromptBuilder
import com.blueocean.ai.engine.ResponseCleaner
import com.blueocean.ai.engine.SessionMode
import com.blueocean.ai.engine.ThinkingLevel
import com.blueocean.ai.hardware.ThermalBand
import kotlinx.coroutines.flow.collect
import java.util.concurrent.TimeUnit

/**
 * Overnight "sleep-time" on-device memory consolidation worker.
 *
 * Runs once per day ONLY while the phone is plugged in, idle, battery-not-low, and thermally cool.
 * Distills new conversations (since the last watermark) and optional upcoming calendar context
 * into compact, deduplicated long-term [com.blueocean.ai.data.UserMemory] facts—keeping storage
 * tiny (kilobytes, not gigabytes) while making the on-device assistant progressively smarter.
 */
class OvernightConsolidationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val prefs = applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastWatermarkMs = prefs.getLong(KEY_LAST_RUN_MS, 0L)
        val nowMs = System.currentTimeMillis()

        val db = BlueOceanDb(applicationContext)
        try {
        val digest = buildOvernightDigest(db, lastWatermarkMs)
        if (digest.isBlank()) {
            val merged = runCatching { db.consolidateDuplicateMemories() }.getOrDefault(0)
            val indexedPhotos = runCatching {
                DeviceToolsEngine.indexNewPhotosBatch(applicationContext, db, maxPerRun = 120)
            }.getOrDefault(0)
            prefs.edit()
                .putLong(KEY_LAST_RUN_MS, nowMs)
                .putInt("last_indexed_photos", indexedPhotos)
                .apply()
            Log.i(TAG, "Overnight consolidation: no new threads; merged=$merged duplicates, indexedPhotos=$indexedPhotos.")
            return Result.success()
        }

        val existingMemories = runCatching { db.listMemories(limit = 40) }.getOrDefault(emptyList())
        val existingBlock = if (existingMemories.isNotEmpty()) {
            existingMemories.joinToString("\n") { "- [${it.category}] ${it.content}" }
        } else {
            "(none yet)"
        }

        val rawExtracted = runCatching {
            if (!BlueOceanCoreRuntime.ensureModelLoaded(applicationContext)) return@runCatching ""
            BlueOceanCoreRuntime.withBackgroundLock {

                val loadedId = BlueOceanCoreRuntime.loadedModelId ?: com.blueocean.ai.engine.ModelCatalog.BUNDLED_MODEL_ID
                val prompt = PromptBuilder.buildChatPrompt(
                    userQuery = buildExtractionInstruction(digest, existingBlock),
                    thinkingLevel = ThinkingLevel.LOW,
                    sessionMode = SessionMode.CHAT,
                    historyTurns = emptyList(),
                    chatTemplate = PromptBuilder.chatTemplateForModel(loadedId),
                    enableTools = false
                )
                val sb = StringBuilder()
                BlueOceanCoreRuntime.llamaBridge.generateStream(
                    prompt = prompt,
                    maxTokens = 280,
                    temperature = 0.2f,
                    topP = 0.9f,
                    topK = 40
                ).collect { ev ->
                    if (!ev.isDone) sb.append(ev.piece)
                }
                ResponseCleaner.cleanForFinal(sb.toString())
            }
        }.getOrDefault("")

        var savedCount = 0
        if (rawExtracted.isNotBlank() && !rawExtracted.equals("NONE", ignoreCase = true)) {
            val parsed = parseExtractedMemoryLines(rawExtracted)
            for ((category, fact) in parsed.take(MAX_FACTS_PER_RUN)) {
                val outcome = db.saveMemory(
                    content = fact,
                    category = category,
                    source = "overnight_consolidation"
                )
                if (outcome is MemorySaveOutcome.Saved) {
                    savedCount++
                }
            }
        }

        val merged = runCatching { db.consolidateDuplicateMemories() }.getOrDefault(0)
        val indexedPhotos = runCatching {
            DeviceToolsEngine.indexNewPhotosBatch(applicationContext, db, maxPerRun = 120)
        }.getOrDefault(0)
        prefs.edit()
            .putLong(KEY_LAST_RUN_MS, nowMs)
            .putInt(KEY_LAST_SAVED_COUNT, savedCount)
            .putInt("last_indexed_photos", indexedPhotos)
            .apply()

        Log.i(TAG, "Overnight consolidation complete: saved=$savedCount new facts, merged=$merged duplicates, indexedPhotos=$indexedPhotos.")
        return Result.success()
        } finally {
            runCatching { db.close() }
        }
    }

    private suspend fun buildOvernightDigest(db: BlueOceanDb, sinceMs: Long): String {
        val recentThreads = runCatching { db.listThreads(limit = 12) }
            .getOrDefault(emptyList())
            .filter { it.updatedAtMs > sinceMs }
            .take(6)

        if (recentThreads.isEmpty()) return ""

        val sb = StringBuilder()
        for (thread in recentThreads) {
            val msgs = runCatching { db.listMessages(thread.id) }.getOrDefault(emptyList())
            if (msgs.isEmpty()) continue
            sb.append("Thread: ").append(thread.title.take(80)).append("\n")
            for (m in msgs.takeLast(6)) {
                val q = m.question.trim().replace("\n", " ").take(240)
                val a = m.answer.trim().replace("\n", " ").take(200)
                if (q.isNotBlank()) sb.append("User: ").append(q).append("\n")
                if (a.isNotBlank()) sb.append("Assistant: ").append(a).append("\n")
                if (sb.length >= MAX_DIGEST_CHARS) break
            }
            if (sb.length >= MAX_DIGEST_CHARS) break
        }

        // Optionally fold in upcoming calendar events if permission is already granted
        val calSummary = runCatching {
            val res = DeviceToolsEngine.readCalendarEvents(applicationContext, daysAhead = 7)
            if (res.missingPermission == null && !res.summary.startsWith("No calendar events")) {
                res.summary.take(500)
            } else ""
        }.getOrDefault("")
        if (calSummary.isNotBlank() && sb.length < MAX_DIGEST_CHARS + 500) {
            sb.append("\nUpcoming Calendar:\n").append(calSummary).append("\n")
        }

        return sb.toString().trim()
    }

    companion object {
        private const val TAG = "OvernightConsolidation"
        private const val WORK_NAME = "blueocean_overnight_consolidation"
        private const val PREFS_NAME = "blueocean_overnight"
        private const val KEY_LAST_RUN_MS = "last_consolidation_ms"
        private const val KEY_LAST_SAVED_COUNT = "last_saved_count"
        private const val MAX_DIGEST_CHARS = 2600
        private const val MAX_FACTS_PER_RUN = 6

        private val LINE_CATEGORY_REGEX = Regex(
            "^\\s*(?:[-*•]+|\\d+[.)])?\\s*\\[(profile|preferences|instructions|projects|people|facts)]\\s*[-:]?\\s*(.+)$",
            RegexOption.IGNORE_CASE
        )

        fun scheduleNightly(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiresCharging(true)
                .setRequiresDeviceIdle(true)
                .setRequiresBatteryNotLow(true)
                .build()

            val req = PeriodicWorkRequestBuilder<OvernightConsolidationWorker>(24, TimeUnit.HOURS)
                .setConstraints(constraints)
                .addTag(WORK_NAME)
                .build()

            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }

        internal fun buildExtractionInstruction(digest: String, existingMemories: String): String =
            "You are performing silent overnight memory consolidation for the user's offline assistant.\n" +
                "Extract up to $MAX_FACTS_PER_RUN durable, high-value personal facts, preferences, ongoing projects, people, or standing instructions from the new activity below.\n" +
                "Rules:\n" +
                "- Skip anything already covered in Existing Memories.\n" +
                "- Skip transient one-off questions, weather, timers, or ephemeral chatter.\n" +
                "- Output ONLY lines in the exact format: [category] concise fact (one sentence, under 160 chars).\n" +
                "- Valid categories: profile, preferences, instructions, projects, people, facts.\n" +
                "- If nothing durable is worth saving, output NONE.\n\n" +
                "Existing Memories:\n$existingMemories\n\n" +
                "New Activity:\n$digest"

        internal fun parseExtractedMemoryLines(rawOutput: String): List<Pair<String, String>> {
            val out = mutableListOf<Pair<String, String>>()
            for (line in rawOutput.lines()) {
                val m = LINE_CATEGORY_REGEX.matchEntire(line.trim()) ?: continue
                val category = MemoryManager.sanitizeCategory(m.groupValues[1])
                val fact = MemoryManager.sanitizeContent(m.groupValues[2])
                if (fact.length >= 6 && MemoryManager.validateForSave(fact) == null) {
                    out += category to fact
                }
            }
            return out
        }
    }
}
