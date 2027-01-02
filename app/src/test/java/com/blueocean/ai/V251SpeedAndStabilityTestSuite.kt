package com.blueocean.ai

import com.blueocean.ai.engine.ToolCallEngine
import com.blueocean.ai.hardware.SnapdragonProfileDetector
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V251SpeedAndStabilityTestSuite {

    private fun readProjectFile(relPath: String): String {
        val candidates = listOf(
            File(relPath),
            File("app/$relPath"),
            File("../$relPath")
        )
        val f = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate $relPath from ${File(".").absolutePath}")
        return f.readText()
    }

    @Test
    fun mmapEnabledOn8GbAndBatchThreadsCappedToNonLittleCores() {
        val profile8Gb = SnapdragonProfileDetector.buildProfile("SM8650", 8L * 1024 * 1024 * 1024)
        assertTrue("8 GB devices must use mmap to avoid 3.6 GiB anonymous heap OOM", profile8Gb.useMmapDefault)

        val cpp = readProjectFile("src/main/cpp/blueocean_jni.cpp")
        assertTrue(
            "batchThreads must be capped to topo.nonLittleCount so prefill never stalls on LITTLE cores",
            cpp.contains("const int batchThreads = std::max(decodeThreads, topo.nonLittleCount);")
        )
        assertTrue(
            "warmup_prefix_internal must use <= 128-token chunks for instant interactive preemption",
            cpp.contains("std::min<int32_t>(static_cast<int32_t>(llama_n_batch(g_ctx)), 128)")
        )
        assertTrue(
            "blueocean_jni.cpp must expose nativeGetContextSize()",
            cpp.contains("Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeGetContextSize")
        )
    }

    @Test
    fun tier0FastPathDoesNotHijackNaturalPhrases() {
        assertNull(ToolCallEngine.tryFastPathDeviceCommand("open a file"))
        assertNull(ToolCallEngine.tryFastPathDeviceCommand("open the door"))
        assertNull(ToolCallEngine.tryFastPathDeviceCommand("call a doctor"))
        assertNull(ToolCallEngine.tryFastPathDeviceCommand("call of duty"))
        assertNull(ToolCallEngine.tryFastPathDeviceCommand("text from image"))
        assertNull(ToolCallEngine.tryFastPathDeviceCommand("text to speech"))
    }

    @Test
    fun dbTransactionAndWorkerLifecycleHardened() {
        val db = readProjectFile("src/main/java/com/blueocean/ai/data/BlueOceanDb.kt")
        assertTrue("upsertPhotoIndex must be wrapped in beginTransaction()", db.contains("db.beginTransaction()"))

        val overnight = readProjectFile("src/main/java/com/blueocean/ai/agent/OvernightConsolidationWorker.kt")
        assertTrue("OvernightConsolidationWorker must close db in finally", overnight.contains("runCatching { db.close() }"))

        val swarm = readProjectFile("src/main/java/com/blueocean/ai/agent/SwarmBackgroundWorker.kt")
        assertTrue("SwarmBackgroundWorker must close db in finally", swarm.contains("runCatching { db.close() }"))
    }
}
