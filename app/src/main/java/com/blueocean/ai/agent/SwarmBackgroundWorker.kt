package com.blueocean.ai.agent

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.blueocean.ai.MainActivity
import com.blueocean.ai.data.AgentTaskStatus
import com.blueocean.ai.data.BlueOceanDb
import com.blueocean.ai.engine.BlueOceanCoreRuntime
import com.blueocean.ai.engine.PromptBuilder
import com.blueocean.ai.engine.ResponseCleaner
import com.blueocean.ai.engine.SessionMode
import com.blueocean.ai.engine.ThinkingLevel
import com.blueocean.ai.hardware.ThermalBand
import com.blueocean.ai.search.CitationVerifier
import com.blueocean.ai.search.SearchConfig
import kotlinx.coroutines.flow.collect
import java.util.concurrent.TimeUnit

/**
 * Proactive on-device background agent runner (offline counterpart to cloud background agents).
 * Performs bounded live/vault research, runs on-device LLM synthesis under cooperative background
 * priority (yielding immediately to interactive chat/voice), persists results into a thread,
 * and delivers a local Android notification.
 */
class SwarmBackgroundWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val taskId = inputData.getLong(KEY_TASK_ID, -1L)
        val objective = inputData.getString(KEY_OBJECTIVE).orEmpty().trim()
        val isReminder = inputData.getBoolean(KEY_IS_REMINDER, false)
        if (objective.isBlank()) return Result.success()

        val db = BlueOceanDb(applicationContext)
        try {
        if (isReminder) {
            if (taskId > 0) db.updateTask(taskId, AgentTaskStatus.VERIFIED, 1.0f, "Reminder delivered: $objective")
            postAgentNotification(
                title = "BlueOcean Reminder",
                body = objective,
                notificationId = (taskId.toInt().takeIf { it > 0 } ?: objective.hashCode())
            )
            return Result.success()
        }

        if (taskId > 0) {
            db.updateTask(taskId, AgentTaskStatus.RUNNING, 0.15f, "Gathering sources for: $objective")
        }

        val outcome = runCatching {
            BlueOceanCoreRuntime.searchEngine.searchAndFetch(
                query = objective,
                config = SearchConfig(maxResults = 4)
            )
        }.getOrNull()
        val sources = outcome?.sources.orEmpty()
        val vaultChunks = runCatching { db.searchVaultChunks(objective, limit = 4) }.getOrDefault(emptyList())

        if (sources.isEmpty() && vaultChunks.isEmpty()) {
            if (runAttemptCount < 2) {
                if (taskId > 0) {
                    db.updateTask(taskId, AgentTaskStatus.PENDING, 0.10f, "Offline; retrying shortly (attempt ${runAttemptCount + 1}/3).")
                }
                return Result.retry()
            }
            val msg = "Background check could not reach live sources and found 0 matching local vault notes."
            if (taskId > 0) db.updateTask(taskId, AgentTaskStatus.FAILED, 1.0f, msg)
            return Result.failure()
        }

        if (taskId > 0) {
            db.updateTask(taskId, AgentTaskStatus.RUNNING, 0.50f, "Synthesizing ${sources.size} web + ${vaultChunks.size} vault sources...")
        }

        val facts = SwarmExecutor.extractFactsAndTimeline(sources, maxFacts = 5)
        val vaultContext = if (vaultChunks.isNotEmpty()) {
            vaultChunks.joinToString("\n") { "[Vault: ${it.docTitle} p.${it.pageNumber}] ${it.body.take(260)}" }
        } else ""

        // Run bounded on-device LLM synthesis if thermally safe
        var synthesized = ""
        run {
            synthesized = runCatching {
                if (!BlueOceanCoreRuntime.ensureModelLoaded(applicationContext)) return@runCatching ""
                BlueOceanCoreRuntime.withBackgroundLock {
                    val loadedId = BlueOceanCoreRuntime.loadedModelId ?: com.blueocean.ai.engine.ModelCatalog.BUNDLED_MODEL_ID
                    val prompt = PromptBuilder.buildChatPrompt(
                        userQuery = "Summarize key findings concisely for background brief: $objective\n\n$vaultContext".trim(),
                        thinkingLevel = ThinkingLevel.LOW,
                        sessionMode = SessionMode.CHAT,
                        sourcesBlock = facts,
                        historyTurns = emptyList(),
                        chatTemplate = PromptBuilder.chatTemplateForModel(loadedId),
                        enableTools = false
                    )
                    val sb = StringBuilder()
                    BlueOceanCoreRuntime.llamaBridge.generateStream(
                        prompt = prompt,
                        maxTokens = 320,
                        temperature = 0.25f,
                        topP = 0.9f,
                        topK = 40
                    ).collect { ev ->
                        if (!ev.isDone) sb.append(ev.piece)
                    }
                    val cleaned = ResponseCleaner.cleanForFinal(sb.toString())
                    CitationVerifier.verify(cleaned, sources).sanitizedText
                }
            }.getOrDefault("")
        }

        val finalSummary = synthesized.ifBlank {
            buildString {
                if (sources.isNotEmpty()) append("Found ${sources.size} sources.\n$facts")
                if (vaultContext.isNotBlank()) {
                    if (isNotEmpty()) append("\n")
                    append(vaultContext)
                }
            }
        }.trim()

        // Persist background brief into a dedicated thread so user can open & follow up
        runCatching {
            val threadId = db.createThread("Brief: ${objective.take(48)}", SessionMode.CHAT)
            db.saveMessage(
                threadId = threadId,
                question = "[Background Agent] $objective",
                answer = finalSummary,
                sources = sources,
                artifacts = emptyList(),
                heroPhoto = null,
                statusLine = "Background brief",
                tokensPerSec = 0.0,
                canvasPayload = null
            )
        }

        val status = if (synthesized.isNotBlank() || sources.isNotEmpty()) {
            AgentTaskStatus.VERIFIED
        } else {
            AgentTaskStatus.DEGRADED
        }
        if (taskId > 0) {
            db.updateTask(taskId, status, 1.0f, finalSummary.take(480))
        }

        postAgentNotification(
            title = "BlueOcean Brief Ready",
            body = finalSummary.take(220),
            notificationId = (taskId.toInt().takeIf { it > 0 } ?: objective.hashCode())
        )
        return Result.success()
        } finally {
            runCatching { db.close() }
        }
    }

    private fun postAgentNotification(title: String, body: String, notificationId: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "BlueOcean Background Agents",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            nm.createNotificationChannel(ch)
        }
        val intent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            applicationContext,
            notificationId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        nm.notify(notificationId, notif)
    }

    companion object {
        const val CHANNEL_ID = "blueocean_agents"
        const val KEY_TASK_ID = "task_id"
        const val KEY_OBJECTIVE = "objective"
        const val KEY_IS_REMINDER = "is_reminder"

        fun enqueue(context: Context, taskId: Long, objective: String) =
            enqueueOneTime(context, taskId, objective)

        fun enqueueOneTime(context: Context, taskId: Long, objective: String, delayMs: Long = 0L, isReminder: Boolean = false) {
            val builder = OneTimeWorkRequestBuilder<SwarmBackgroundWorker>()
                .setInputData(
                    Data.Builder()
                        .putLong(KEY_TASK_ID, taskId)
                        .putString(KEY_OBJECTIVE, objective)
                        .putBoolean(KEY_IS_REMINDER, isReminder)
                        .build()
                )
            if (delayMs > 0L) {
                builder.setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            }
            WorkManager.getInstance(context).enqueue(builder.build())
        }

        fun enqueuePeriodic(context: Context, uniqueName: String, taskId: Long, objective: String, intervalHours: Long) {
            val constraints = Constraints.Builder()
                .setRequiresBatteryNotLow(true)
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<SwarmBackgroundWorker>(
                intervalHours.coerceAtLeast(1L),
                TimeUnit.HOURS
            )
                .setConstraints(constraints)
                .setInputData(
                    Data.Builder()
                        .putLong(KEY_TASK_ID, taskId)
                        .putString(KEY_OBJECTIVE, objective)
                        .build()
                )
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                uniqueName,
                ExistingPeriodicWorkPolicy.UPDATE,
                req
            )
        }
    }
}
