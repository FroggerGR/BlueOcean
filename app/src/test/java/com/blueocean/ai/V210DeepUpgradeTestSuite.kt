package com.blueocean.ai

import com.blueocean.ai.agent.SwarmExecutor
import com.blueocean.ai.agent.SwarmModelProfile
import com.blueocean.ai.agent.SwarmWorkerSpec
import com.blueocean.ai.agent.WorkerExecutionLane
import com.blueocean.ai.agent.SwarmWorkerRole
import com.blueocean.ai.assistant.LocalNotificationItem
import com.blueocean.ai.assistant.NotificationContextBridge
import com.blueocean.ai.data.AgentTaskStatus
import com.blueocean.ai.data.EmbeddingCodec
import com.blueocean.ai.data.HybridRagEngine
import com.blueocean.ai.data.MemoryManager
import com.blueocean.ai.engine.AgentTurnPipeline
import com.blueocean.ai.engine.InlineWidgetEngine
import com.blueocean.ai.engine.InlineWidgetSpec
import com.blueocean.ai.engine.ModelCatalog
import com.blueocean.ai.engine.RepetitionGuard
import com.blueocean.ai.engine.ThinkingLevel
import com.blueocean.ai.engine.ToolCallEngine
import com.blueocean.ai.engine.overlay.CognitiveOverlayEngine
import com.blueocean.ai.engine.overlay.GbnfGrammarLibrary
import com.blueocean.ai.engine.overlay.ModelFamily
import com.blueocean.ai.engine.overlay.OverlayIntent
import com.blueocean.ai.hardware.ThermalBand
import com.blueocean.ai.search.SearchOutcome
import com.blueocean.ai.search.WebSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deep regression & upgrade verification suite for BlueOcean v2.1.0:
 * covers Swarming reliability, Memory fallback & Unicode, INT8 RAG, Siri-AI notification bridge,
 * Inline Widgets, RepetitionGuard code-fence safety, and Phase 5 Cognitive Overlay.
 */
class V210DeepUpgradeTestSuite {

    @Test
    fun swarmExecutor_marksResearchFailedWhenZeroSourcesReturned() = runBlocking {
        val statuses = mutableMapOf<String, AgentTaskStatus>()
        val executor = SwarmExecutor(
            searchFn = { emptyList<WebSource>() to emptyList() },
            generateFn = { _, _, _, _ -> "Offline fallback synthesis." to 18.0 }
        )
        val workers = listOf(
            SwarmWorkerSpec("w_res", SwarmWorkerRole.WEB_RESEARCH, "Live Search", WorkerExecutionLane.IO_PARALLEL, "solid state battery 2026"),
            SwarmWorkerSpec("w_syn", SwarmWorkerRole.SYNTHESIS, "Synthesis", WorkerExecutionLane.LLM_SERIALIZED, "solid state battery 2026")
        )
        val result = executor.execute(workers, onTelemetry = { list -> list.forEach { statuses[it.id] = it.status } })
        assertTrue(result.searchFailed)
        assertEquals(AgentTaskStatus.FAILED, statuses["w_res"])
    }

    @Test
    fun swarmExecutor_marksCanvasDegradedWhenDefectRemains() = runBlocking {
        val statuses = mutableMapOf<String, AgentTaskStatus>()
        val brokenHtml = "<blueocean_canvas title=\"Broken\"><html><body><script>function x() {</script></body></html></blueocean_canvas>"
        val executor = SwarmExecutor(
            searchFn = { emptyList<WebSource>() to emptyList() },
            generateFn = { worker, _, _, _ ->
                if (worker.role == SwarmWorkerRole.CANVAS_BUILDER) brokenHtml to 22.0 else "Summary ready." to 25.0
            },
            repairFn = { _, _, _, _, _ -> brokenHtml to 20.0 }
        )
        val workers = listOf(
            SwarmWorkerSpec("w_bld", SwarmWorkerRole.CANVAS_BUILDER, "Canvas Builder", WorkerExecutionLane.LLM_SERIALIZED, "build interactive app"),
            SwarmWorkerSpec("w_syn", SwarmWorkerRole.SYNTHESIS, "Synthesis", WorkerExecutionLane.LLM_SERIALIZED, "build interactive app")
        )
        executor.execute(workers, onTelemetry = { list -> list.forEach { statuses[it.id] = it.status } })
        assertEquals(AgentTaskStatus.DEGRADED, statuses["w_bld"])
    }

    @Test
    fun swarmModelProfile_honorsDetailedCanvasAndDeepResearchFlags() {
        val base = SwarmModelProfile.forModelId(ModelCatalog.BUNDLED_MODEL_ID, isDetailedCanvas = false, isDeepResearch = false)
        val deep = SwarmModelProfile.forModelId(ModelCatalog.BUNDLED_MODEL_ID, isDetailedCanvas = true, isDeepResearch = true)
        assertTrue(deep.builderMaxTokens >= base.builderMaxTokens)
        assertTrue(deep.synthesisMaxTokens >= base.synthesisMaxTokens)
    }

    @Test
    fun memoryManager_explicitSaveIntentFallbackAndUnicode() {
        val extracted = MemoryManager.extractFallbackMemoryFromExplicitIntent("Remember that I prefer Kotlin over Java")
        assertEquals("I prefer Kotlin over Java", extracted)
        assertNull(MemoryManager.extractFallbackMemoryFromExplicitIntent("What is the weather today?"))

        val unicodeNorm = MemoryManager.normalizeForDedup("Café München Αθήνα 2026")
        assertTrue(unicodeNorm.contains("café"))
        assertTrue(unicodeNorm.contains("αθήνα"))
    }

    @Test
    fun agentTurnPipeline_sanitizesUnclosedThinkAndTrailingEog() {
        val raw = "<think>\nchecking calendar\n<tool_call>{\"name\":\"calendar_events\",\"arguments\":{}}</tool_call><|im_end|>"
        val clean = AgentTurnPipeline.sanitizeRawTurnForToolContinuation(raw)
        assertFalse(clean.contains("<|im_end|>"))
        assertTrue(clean.contains("</think>"))
    }

    @Test
    fun embeddingCodec_int8RoundTripPreservesCosineSimilarity() {
        val v = FloatArray(64) { i -> kotlin.math.sin(i * 0.3f) }
        val encoded = EmbeddingCodec.encodeInt8(v)
        val decoded = EmbeddingCodec.decodeInt8(encoded, 64)
        val sim = EmbeddingCodec.cosine(v, decoded)
        assertTrue("Expected cosine > 0.99, got $sim", sim > 0.99)
    }

    @Test
    fun toolCallEngine_recoversUnclosedToolCallAtEof() {
        val truncated = "<tool_call>{\"name\":\"create_reminder\",\"arguments\":{\"title\":\"Call dentist\",\"minutes\":\"20\"}}"
        val calls = ToolCallEngine.parseToolCalls(truncated)
        assertEquals(1, calls.size)
        assertEquals("create_reminder", calls[0].name)
        assertEquals("Call dentist", calls[0].arguments["title"])
    }

    @Test
    fun notificationContextBridge_filtersPasswordManagersAndMatchesQueries() {
        NotificationContextBridge.clear()
        assertTrue(NotificationContextBridge.isDeniedPackage("com.bitwarden.mobile"))
        assertFalse(NotificationContextBridge.isDeniedPackage("com.google.android.apps.messaging"))

        NotificationContextBridge.push(
            LocalNotificationItem(
                packageName = "com.google.android.apps.messaging",
                appLabel = "Messages",
                postTimeMs = System.currentTimeMillis(),
                title = "Dr. Smith Office",
                text = "Your appointment is moved to 3:30 PM tomorrow.",
                category = "msg"
            )
        )
        val hits = NotificationContextBridge.queryRecent("appointment")
        assertEquals(1, hits.size)
        assertEquals("Dr. Smith Office", hits[0].title)
        NotificationContextBridge.clear()
    }

    @Test
    fun inlineWidgetEngine_parsesAllWidgetTypesAndDropsMalformedJson() {
        val raw = """
            Here is your comparison:
            <blueocean_widget type="metrics" title="Key Stats">{"metrics":[{"label":"Speed","value":"42 tok/s","delta":"+35%"}]}</blueocean_widget>
            <blueocean_widget type="bars" title="RAM">{"unit":"GB","bars":[{"label":"Q4","value":2.6},{"label":"BitNet","value":0.9}]}</blueocean_widget>
            <blueocean_widget type="metrics" title="Broken">{not valid json</blueocean_widget>
            Done.
        """.trimIndent()
        val (prose, widgets) = InlineWidgetEngine.extractAndStrip(raw, maxWidgets = 3)
        assertFalse(prose.contains("<blueocean_widget"))
        assertFalse(prose.contains("{not valid json"))
        assertEquals(2, widgets.size)
        assertTrue(widgets[0] is InlineWidgetSpec.MetricGrid)
        assertTrue(widgets[1] is InlineWidgetSpec.BarComparison)
    }

    @Test
    fun cognitiveOverlay_routesIntentsScoresCandidatesAndRespectsThermalGuard() {
        val plan = CognitiveOverlayEngine.routeAndPlan("build an interactive mortgage calculator", ThinkingLevel.LOW)
        assertEquals(OverlayIntent.CANVAS, plan.intent)
        assertEquals("canvas", plan.specialistLoraTag)
        assertTrue(plan.steps.isNotEmpty())

        assertEquals(ModelFamily.QWEN3_5, CognitiveOverlayEngine.detectModelFamily(ModelCatalog.BUNDLED_MODEL_ID))
        assertEquals(ModelFamily.LFM3, CognitiveOverlayEngine.detectModelFamily(ModelCatalog.LFM3_FAST_MODEL_ID))

        val grammar = GbnfGrammarLibrary.buildToolCallGrammar(listOf("web_search", "save_memory"))
        assertTrue(grammar.contains("web_search"))
        assertTrue(grammar.contains("save_memory"))

        val sources = listOf(WebSource(1, "Test", "https://example.com", "example.com", "fact", "fact", "test"))
        val best = CognitiveOverlayEngine.selectBestCandidate(
            candidates = listOf(
                "Bad answer with fake citations [9] [10] [11].",
                "Verified concise answer grounded in the source [1]."
            ),
            sources = sources
        )
        assertEquals(1, best.candidateIndex)

        assertTrue(CognitiveOverlayEngine.shouldRunBestOfN(ThinkingLevel.HIGH, isVoiceCall = false, thermalBand = ThermalBand.NOMINAL))
        assertFalse(CognitiveOverlayEngine.shouldRunBestOfN(ThinkingLevel.HIGH, isVoiceCall = true, thermalBand = ThermalBand.NOMINAL))
        assertFalse(CognitiveOverlayEngine.shouldRunBestOfN(ThinkingLevel.HIGH, isVoiceCall = false, thermalBand = ThermalBand.HARD_THROTTLE))
    }

    @Test
    fun repetitionGuard_preservesFencedCodeBlocksAndFindsNullSafeModel() {
        val code = "```kotlin\nval a = computeSomethingLongEnough()\nval a = computeSomethingLongEnough()\n```\nAll done."
        val check = RepetitionGuard.checkStreaming(code)
        assertFalse(check.tripped)
        assertNull(ModelCatalog.findById("nonexistent-model-id"))
        assertNotNull(ModelCatalog.findById(ModelCatalog.BUNDLED_MODEL_ID))
    }
}
