package com.blueocean.ai

import com.blueocean.ai.agent.OvernightConsolidationWorker
import com.blueocean.ai.assistant.ScreenAction
import com.blueocean.ai.assistant.ScreenInteractionBridge
import com.blueocean.ai.engine.ChatTemplate
import com.blueocean.ai.engine.ParsedToolCall
import com.blueocean.ai.engine.PromptBuilder
import com.blueocean.ai.engine.ToolCallEngine
import com.blueocean.ai.search.SearchConfig
import com.blueocean.ai.search.WebSearchEngine
import com.blueocean.ai.voice.DynamicPausePolicy
import com.blueocean.ai.voice.VoiceSpeechSegmenter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V240OptimizationAndAgentTestSuite {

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
    fun phase1NativeBackendEnablesHexagonVulkanStopSeqsAndWarmup() {
        val cmake = readProjectFile("src/main/cpp/CMakeLists.txt")
        assertTrue(cmake.contains("BLUEOCEAN_ENABLE_OPENCL"))
        assertTrue(cmake.contains("GGML_OPENCL_USE_ADRENO_BIN_KERNELS"))
        assertTrue(cmake.contains("GGML_OPENCL_TARGET_VERSION 200"))

        val cpp = readProjectFile("src/main/cpp/blueocean_jni.cpp")
        assertTrue(cpp.contains("CAP_OPENCL_GPU"))
        assertTrue(cpp.contains("kInclusiveStopSeqs"))
        assertTrue(cpp.contains("\"<tool_call|>\""))
        assertTrue(cpp.contains("\"</tool_call>\""))
        assertTrue(cpp.contains("nativeWarmupPrefix"))
        assertTrue(cpp.contains("pin_to_performance_cores(cparams.n_threads)"))
        assertTrue(cpp.contains("llama_attach_threadpool(g_ctx, g_threadpool_decode, g_threadpool_batch)"))
        assertTrue(cpp.contains("std::try_to_lock"))
        assertTrue(cpp.contains("nativeGetActiveGpuLayers"))
        assertTrue(cpp.contains("cp.op_offload = gpuOffloadActive"))

    }

    @Test
    fun phase2VoiceSpeakerLockStreamingSegmenterAndDynamicPauseBounds() {
        val voiceEngine = readProjectFile("src/main/java/com/blueocean/ai/voice/VoiceEngine.kt")
        assertTrue(voiceEngine.contains("AudioDeviceInfo.TYPE_BUILTIN_SPEAKER"))
        assertTrue(voiceEngine.contains("OnCommunicationDeviceChangedListener"))
        assertFalse(voiceEngine.contains("AudioDeviceInfo.TYPE_BLUETOOTH_SCO"))

        val seg = VoiceSpeechSegmenter()
        val early = seg.drainReady(
            "When you are cruising down the highway with the windows rolled down, the breeze feels great"
        )
        assertEquals("First clause should flush early before full sentence period", 1, early.size)
        assertTrue(early.first().text.contains("windows rolled down"))

        val warmup = PromptBuilder.buildVoiceWarmupPrefix(
            chatTemplate = ChatTemplate.GEMMA4,
            includeScreenTools = true
        )
        assertTrue(warmup.contains("<|tool>declaration:toggle_flashlight{"))
        assertTrue(warmup.contains("<|tool>declaration:screen_action{"))

        val policy = DynamicPausePolicy(kotlin.random.Random(42))
        for (i in 0 until 20) {
            val p = policy.nextPauseMs(
                completedSentence = "That sounds good.",
                nextSentence = if (i % 3 == 0) "and let's roll." else "Next topic.",
                isParagraphBreak = (i % 2 == 0)
            )
            assertTrue("Pause $p must stay in [200, 900]", p in 200L..900L)
        }
    }

    @Test
    fun phase3DeviceToolArgumentParsersHandleOffSynonymsNullToggleAndFlexibleTime() {
        assertEquals(true, ToolCallEngine.parseOptionalBooleanState(mapOf("enabled" to "true")))
        assertEquals(true, ToolCallEngine.parseOptionalBooleanState(mapOf("state" to "on")))
        assertEquals(false, ToolCallEngine.parseOptionalBooleanState(mapOf("enabled" to "false")))
        assertEquals(false, ToolCallEngine.parseOptionalBooleanState(mapOf("enabled" to "off")))
        assertEquals(false, ToolCallEngine.parseOptionalBooleanState(mapOf("state" to "disable")))
        assertEquals(false, ToolCallEngine.parseOptionalBooleanState(mapOf("action" to "turn off")))
        assertNull(ToolCallEngine.parseOptionalBooleanState(emptyMap()))
        assertNull(ToolCallEngine.parseOptionalBooleanState(mapOf("state" to "toggle")))

        assertEquals(300, ToolCallEngine.parseFlexibleSeconds(null, "5", null))
        assertEquals(90, ToolCallEngine.parseFlexibleSeconds("1m 30s", null, null))
        assertEquals(3600, ToolCallEngine.parseFlexibleSeconds("1 hour", null, null))
        assertEquals(45, ToolCallEngine.parseFlexibleSeconds("45", null, null))

        assertEquals(Pair(7, 30), ToolCallEngine.parseFlexibleAlarmTime(null, null, "7:30 am"))
        assertEquals(Pair(19, 15), ToolCallEngine.parseFlexibleAlarmTime(null, null, "7:15 pm"))
        assertEquals(Pair(0, 0), ToolCallEngine.parseFlexibleAlarmTime(null, null, "12:00 am"))
        assertEquals(Pair(14, 45), ToolCallEngine.parseFlexibleAlarmTime("14", "45", null))

        val toolCode = readProjectFile("src/main/java/com/blueocean/ai/engine/ToolCallEngine.kt")
        assertFalse(
            "open_app must not be shadowed in the get_device_status branch",
            toolCode.contains("\"get_device_status\", \"device_status\", \"battery_status\", \"open_app\"")
        )
    }

    @Test
    fun phase4AutonomousScreenAgentActionsAndSafetyGuards() = runBlocking {
        val engine = WebSearchEngine()
        val cfg = SearchConfig()

        val clickNodeRes = ToolCallEngine.executeToolCall(
            ParsedToolCall("screen_action", mapOf("action" to "tap", "node_id" to "7"), ""),
            engine,
            cfg
        )
        assertEquals(ScreenAction.ClickNode(7), clickNodeRes.proposedScreenAction)

        val readRes = ToolCallEngine.executeToolCall(
            ParsedToolCall("screen_action", mapOf("action" to "read_screen"), ""),
            engine,
            cfg
        )
        assertEquals(ScreenAction.ReadScreen, readRes.proposedScreenAction)

        val imgRes = ToolCallEngine.executeToolCall(
            ParsedToolCall("screen_action", mapOf("action" to "describe_image", "node_id" to "12"), ""),
            engine,
            cfg
        )
        assertEquals(ScreenAction.InspectScreenImage(12), imgRes.proposedScreenAction)

        assertTrue(ScreenInteractionBridge.isSensitiveAction(ScreenAction.TypeText("hello")))
        assertFalse(ScreenInteractionBridge.isSensitiveAction(ScreenAction.ScrollDown))
        assertFalse(ScreenInteractionBridge.isSensitiveAction(ScreenAction.ReadScreen))
        assertFalse(ScreenInteractionBridge.isSensitiveAction(ScreenAction.OpenApp("X")))
    }

    @Test
    fun phase5OvernightConsolidationParsesDurableFactsAndEnforcesIdleChargingConstraints() {
        val raw = """
            - [preferences] Prefers dark mode and direct technical answers without filler.
            - [projects] Building the BlueOcean offline Android AI assistant.
            - [facts] What is the weather right now?
            - [people] Collaborates with Alex on Snapdragon NPU benchmarks.
        """.trimIndent()
        val parsed = OvernightConsolidationWorker.parseExtractedMemoryLines(raw)
        assertEquals(3, parsed.size)
        assertEquals("preferences", parsed[0].first)
        assertEquals("projects", parsed[1].first)
        assertEquals("people", parsed[2].first)

        val workerCode = readProjectFile("src/main/java/com/blueocean/ai/agent/OvernightConsolidationWorker.kt")
        assertTrue(workerCode.contains("setRequiresCharging(true)"))
        assertTrue(workerCode.contains("setRequiresDeviceIdle(true)"))
        assertTrue(workerCode.contains("withBackgroundLock"))
        val vmCode = readProjectFile("src/main/java/com/blueocean/ai/ui/BlueOceanViewModel.kt")
        assertFalse(
            "startVoiceCall must never call ensureModelLoaded inside withInteractivePriority (non-reentrant Mutex deadlock)",
            vmCode.contains("withInteractivePriority {\n                    if (BlueOceanCoreRuntime.ensureModelLoaded")
        )
        assertTrue(workerCode.contains("consolidateDuplicateMemories()"))
    }
}
