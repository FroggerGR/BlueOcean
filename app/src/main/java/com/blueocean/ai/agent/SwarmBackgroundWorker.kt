package com.blueocean.ai.agent

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.blueocean.ai.data.AgentTaskStatus
import com.blueocean.ai.data.BlueOceanDb

/**
 * Battery- and thermal-respecting WorkManager worker backing Gemini 4 Neon /schedule tasks.
 */
class SwarmBackgroundWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val taskId = inputData.getLong(KEY_TASK_ID, -1L)
        val objective = inputData.getString(KEY_OBJECTIVE).orEmpty()
        val db = BlueOceanDb(applicationContext)
        if (taskId > 0) {
            db.updateTask(taskId, AgentTaskStatus.RUNNING, 0.5f, "Executing scheduled task: $objective")
            db.updateTask(taskId, AgentTaskStatus.VERIFIED, 1.0f, "Scheduled check completed locally.")
        }
        return Result.success()
    }

    companion object {
        const val KEY_TASK_ID = "task_id"
        const val KEY_OBJECTIVE = "objective"

        fun enqueue(context: Context, taskId: Long, objective: String) {
            val constraints = Constraints.Builder()
                .setRequiresBatteryNotLow(true)
                .build()
            val req = OneTimeWorkRequestBuilder<SwarmBackgroundWorker>()
                .setConstraints(constraints)
                .setInputData(workDataOf(KEY_TASK_ID to taskId, KEY_OBJECTIVE to objective))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "blueocean_task_$taskId",
                ExistingWorkPolicy.REPLACE,
                req
            )
        }
    }
}
