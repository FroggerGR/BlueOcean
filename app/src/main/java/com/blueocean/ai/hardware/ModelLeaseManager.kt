package com.blueocean.ai.hardware

import android.app.ActivityManager
import android.content.Context
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class LeaseSnapshot(
    val activeModelId: String?,
    val availRamMb: Long,
    val lowMemory: Boolean
)

/**
 * Ported Frogger ModelLeaseManager: guarantees strictly serialized single-heavy-model
 * occupancy on mobile unified LPDDR5X RAM to avoid Samsung One UI lmkd kills.
 */
class ModelLeaseManager(private val context: Context) {
    private val leaseMutex = Mutex()
    @Volatile
    private var activeModelId: String? = null

    fun memorySnapshot(): LeaseSnapshot {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return LeaseSnapshot(
            activeModelId = activeModelId,
            availRamMb = mi.availMem / (1024L * 1024L),
            lowMemory = mi.lowMemory
        )
    }

    suspend fun <T> withModelLease(
        modelId: String,
        requiredHeadroomMb: Long = 1280L,
        onSwitchRequired: suspend (previousId: String?) -> Unit,
        block: suspend () -> T
    ): T = leaseMutex.withLock {
        val snap = memorySnapshot()
        if (activeModelId != modelId) {
            onSwitchRequired(activeModelId)
            activeModelId = modelId
        } else if (snap.lowMemory || snap.availRamMb < requiredHeadroomMb) {
            onSwitchRequired(activeModelId)
            activeModelId = modelId
        }
        block()
    }

    suspend fun release(onUnload: suspend () -> Unit) = leaseMutex.withLock {
        onUnload()
        activeModelId = null
    }
}
