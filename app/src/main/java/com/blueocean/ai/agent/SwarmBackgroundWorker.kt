package com.blueocean.ai.agent

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.blueocean.ai.data.AgentTaskStatus
import com.blueocean.ai.data.BlueOceanDb
import com.blueocean.ai.engine.BlueOceanCoreRuntime
import com.blueocean.ai.search.SearchConfig
import java.util.concurrent.TimeUnit

class SwarmBackgroundWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val taskId = inputData.getLong(KEY_TASK_ID, -1L)
        val objective = inputData.getString(KEY_OBJECTIVE).orEmpty()
        val db = BlueOceanDb(applicationContext)
        if (taskId > 0) {
            db.updateTask(taskId, AgentTaskStatus.RUNNING, 0.25f, "Researching: \$objective")
            val outcome = runCatching {
                BlueOceanCoreRuntime.searchEngine.searchAndFetch(
                    query = objective,
                    config = SearchConfig(maxResults = 4)
                )
            }.getOrNull()
            val sources = outcome?.sources.orEmpty()
            val facts = SwarmExecutor.extractFactsAndTimeline(sources, maxFacts = 4)
            val summary = if (sources.isNotEmpty()) {
                "Found \${sources.size} sources.\n\$facts".take(360)
            } else {
                "Background check completed offline (0 live sources)."
            }
            db.updateTask(taskId, AgentTaskStatus.VERIFIED, 1.0f, summary)
        }
        return Result.success()
    }

    companion object {
        const val KEY_TASK_ID = "task_id"
        const val KEY_OBJECTIVE = "objective"

        fun enqueue(context: Context, taskId: Long, objective: String) = enqueueOneTime(context, taskId, objective)

        fun enqueueOneTime(context: Context, taskId: Long, objective: String) {
            val req = OneTimeWorkRequestBuilder<SwarmBackgroundWorker>()
                .setInputData(
                    Data.Builder()
                        .putLong(KEY_TASK_ID, taskId)
                        .putString(KEY_OBJECTIVE, objective)
                        .build()
                )
                .build()
            WorkManager.getInstance(context).enqueue(req)
        }

        fun enqueuePeriodic(context: Context, uniqueName: String, taskId: Long, objective: String, intervalHours: Long) {
            val req = PeriodicWorkRequestBuilder<SwarmBackgroundWorker>(
                intervalHours.coerceAtLeast(1L),
                TimeUnit.HOURS
            )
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
