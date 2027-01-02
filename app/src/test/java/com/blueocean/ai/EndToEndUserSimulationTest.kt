package com.blueocean.ai

import com.blueocean.ai.agent.SwarmExecutor
import com.blueocean.ai.agent.SwarmWorkerRole
import com.blueocean.ai.agent.SwarmWorkerSpec
import com.blueocean.ai.agent.WorkerExecutionLane
import com.blueocean.ai.assistant.LocalNotificationItem
import com.blueocean.ai.assistant.NotificationContextBridge
import com.blueocean.ai.data.AgentTaskStatus
import com.blueocean.ai.data.EmbeddingCodec
import com.blueocean.ai.data.MemoryManager
import com.blueocean.ai.engine.InlineWidgetEngine
import com.blueocean.ai.engine.InlineWidgetSpec
import com.blueocean.ai.engine.ModelCatalog
import com.blueocean.ai.engine.RepetitionGuard
import com.blueocean.ai.engine.ThinkingLevel
import com.blueocean.ai.engine.ToolCallEngine
import com.blueocean.ai.engine.overlay.CognitiveOverlayEngine
import com.blueocean.ai.engine.overlay.GbnfGrammarLibrary
import com.blueocean.ai.engine.overlay.OverlayIntent
import com.blueocean.ai.hardware.ThermalBand
import com.blueocean.ai.search.CitationVerifier
import com.blueocean.ai.search.WebSource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

/**
 * Full End-to-End End-User Simulation Suite for BlueOcean v2.1.1.
 * Exercises every user-facing capability with the real exported INT8 micro-trained weights
 * (router_weights.json + verifier_weights.json) and verifies all edge cases.
 */
class EndToEndUserSimulationTest {

    companion object {
        @JvmStatic
        @BeforeClass
        fun loadRealExportedMicroModels() {
            val routerFile = listOf(
                File("src/main/assets/router_weights.json"),
                File("app/src/main/assets/router_weights.json")
            ).firstOrNull { it.exists() }
            val verifierFile = listOf(
                File("src/main/assets/verifier_weights.json"),
                File("app/src/main/assets/verifier_weights.json")
            ).firstOrNull { it.exists() }

            assertNotNull("router_weights.json asset must exist", routerFile)
            assertNotNull("verifier_weights.json asset must exist", verifierFile)
            assertTrue("Router weights failed to load", CognitiveOverlayEngine.loadRouterWeightsFromJson(routerFile!!.readText()))
            assertTrue("Verifier weights failed to load", CognitiveOverlayEngine.loadVerifierWeightsFromJson(verifierFile!!.readText()))
            assertTrue(CognitiveOverlayEngine.isNeuralRouterLoaded)
            assertTrue(CognitiveOverlayEngine.isNeuralVerifierLoaded)
        }
    }

    @Test
    fun sim01_endUserIntentRoutingAcrossAllEightCapabilities() {
        val cases = listOf(
            "Analyze this image and read the receipt text" to OverlayIntent.VISION,
            "What does my uploaded pdf in my vault say about warranty?" to OverlayIntent.VAULT,
            "Remember that I prefer Kotlin over Java" to OverlayIntent.MEMORY,
            "Set a reminder in 20 minutes to call the dentist" to OverlayIntent.TOOL,
            "Build an interactive orbit simulator web app" to OverlayIntent.CANVAS,
            "/swarm deep research on solid state batteries 2026" to OverlayIntent.SWARM,
            "What is the latest news on Snapdragon 8 Elite today?" to OverlayIntent.SEARCH,
            "Explain recursion with a simple analogy" to OverlayIntent.CHAT
        )
        for ((prompt, expected) in cases) {
            val plan = CognitiveOverlayEngine.routeAndPlan(prompt, ThinkingLevel.LOW, isVoiceCall = false)
            assertEquals("Misrouted prompt: '$prompt'", expected, plan.intent)
        }
    }

    @Test
    fun sim02_microTrainedNeuralVerifierRejectsAllSmallLlmFailureModes() {
        val prompt = "Compare battery density and charging speed of solid state batteries in 2026."
        val sources = listOf(
            WebSource(1, "Solid State Review 2026", "https://example.com/1", "example.com", "450 Wh/kg energy density", "450 Wh/kg energy density and 10-minute 10-80% charge.", "web"),
            WebSource(2, "EV Battery Benchmark", "https://example.com/2", "example.com", "Cycle life 1500 cycles", "Cycle life exceeds 1500 cycles at 25C.", "web")
        )
        val goodAnswer = "Solid-state cells in 2026 reach 450 Wh/kg energy density with 10-minute 10-80% fast charging [1], while maintaining over 1,500 charge cycles [2]."

        val badCandidates = listOf(
            "Solid state batteries are great [9] [10] [11] [12].",
            "Solid state batteries are fast and fast and fast and fast and fast and fast and fast and fast.",
            "<think>internal reasoning leak</think> Solid state batteries are good.",
            "As an AI language model, I cannot assist with that request.",
            "Yes."
        )

        for (bad in badCandidates) {
            val best = CognitiveOverlayEngine.selectBestCandidate(
                candidates = listOf(bad, goodAnswer),
                sources = sources,
                prompt = prompt
            )
            assertEquals("Verifier should prefer grounded answer over: '$bad'", 1, best.candidateIndex)
            assertNotNull("Neural verifier probability must be populated", best.neuralProbability)
            assertTrue("Good answer neural prob should exceed 0.6", (best.neuralProbability ?: 0.0) > 0.6)
        }
    }

    @Test
    fun sim03_endUserImageAndVisionToolFlow() {
        val visionCall = ToolCallEngine.parseToolCalls(
            """<tool_call>{"name":"inspect_photo","arguments":{"query":"receipt"}}</tool_call>"""
        )
        assertEquals(1, visionCall.size)
        assertEquals("inspect_photo", visionCall[0].name)
        assertEquals("receipt", visionCall[0].arguments["query"])

        val plan = CognitiveOverlayEngine.routeAndPlan("Extract the text from this attached image", ThinkingLevel.LOW)
        assertEquals(OverlayIntent.VISION, plan.intent)
        assertTrue(plan.steps.isNotEmpty())
    }

    @Test
    fun sim04_endUserMemorySaveBulkImportAndConsolidationFlow() {
        // Explicit user save fallback (even if small LLM forgets save_memory tool)
        val fact1 = MemoryManager.extractFallbackMemoryFromExplicitIntent("Remember that I live in Huntsville, Alabama")
        assertEquals("I live in Huntsville, Alabama", fact1)

        val fact2 = MemoryManager.extractFallbackMemoryFromExplicitIntent("Don't forget that my preferred language is Kotlin")
        assertEquals("my preferred language is Kotlin", fact2)

        // Bulk paste detection
        val pasted = """
            Save this to your memory:
            - Lives in Huntsville, AL
            - Prefers offline-first Android apps
            - Works on BlueOcean AI
        """.trimIndent()
        assertTrue(MemoryManager.looksLikeBulkMemoryPaste(pasted))

        // Deduplication Jaccard similarity
        val simHigh = MemoryManager.jaccardSimilarity("i prefer kotlin over java", "i prefer kotlin over java always")
        val simLow = MemoryManager.jaccardSimilarity("i prefer kotlin over java", "my favorite coffee is espresso")
        assertTrue("Similar memories should have high Jaccard ($simHigh)", simHigh >= 0.78)
        assertTrue("Unrelated memories should have low Jaccard ($simLow)", simLow < 0.25)
    }

    @Test
    fun sim05_endUserLocalVaultInt8SemanticEmbeddingRoundtrip() {
        val vecA = floatArrayOf(0.8f, 0.5f, -0.2f, 0.1f, 0.9f, -0.4f, 0.3f, 0.0f)
        val vecB = floatArrayOf(0.78f, 0.48f, -0.18f, 0.12f, 0.88f, -0.35f, 0.28f, 0.02f)
        val vecC = floatArrayOf(-0.8f, -0.5f, 0.2f, -0.1f, -0.9f, 0.4f, -0.3f, 0.0f)

        val qA = EmbeddingCodec.encodeInt8(vecA)
        val qB = EmbeddingCodec.encodeInt8(vecB)
        val qC = EmbeddingCodec.encodeInt8(vecC)

        val simSame = EmbeddingCodec.cosine(EmbeddingCodec.decodeInt8(qA, vecA.size), EmbeddingCodec.decodeInt8(qB, vecB.size))
        val simOpp = EmbeddingCodec.cosine(EmbeddingCodec.decodeInt8(qA, vecA.size), EmbeddingCodec.decodeInt8(qC, vecC.size))
        assertTrue("Near-identical quantized vectors must have >0.98 cosine ($simSame)", simSame > 0.98)
        assertTrue("Opposite quantized vectors must have <-0.98 cosine ($simOpp)", simOpp < -0.98)
    }

    @Test
    fun sim06_endUserSwarmingSuccessFailureAndCanvasDegradation() = runBlocking {
        // 6A: Healthy multi-worker swarm returns VERIFIED with grounded citations
        val okStatuses = mutableMapOf<String, AgentTaskStatus>()
        val source = WebSource(1, "Android NDK Guide", "https://developer.android.com/ndk", "developer.android.com", "16 KB page alignment", "16 KB ELF page alignment required.", "web")
        val okExecutor = SwarmExecutor(
            searchFn = { listOf(source) to emptyList() },
            generateFn = { _, _, _, _ -> "Android 15+ enforces 16 KB page alignment [1]." to 24.0 }
        )
        val okWorkers = listOf(
            SwarmWorkerSpec("w_res", SwarmWorkerRole.WEB_RESEARCH, "Research", WorkerExecutionLane.IO_PARALLEL, "Android 16KB alignment"),
            SwarmWorkerSpec("w_syn", SwarmWorkerRole.SYNTHESIS, "Synthesize", WorkerExecutionLane.LLM_SERIALIZED, "Android 16KB alignment")
        )
        val okRes = okExecutor.execute(okWorkers, onTelemetry = { list -> list.forEach { okStatuses[it.id] = it.status } })
        assertFalse(okRes.searchFailed)
        assertEquals(AgentTaskStatus.VERIFIED, okStatuses["w_res"])
        assertEquals(AgentTaskStatus.VERIFIED, okStatuses["w_syn"])
        val verified = CitationVerifier.verify(okRes.finalAnswer, okRes.sources)
        assertEquals(0, verified.strippedPhantomCount)
        assertTrue(verified.citedIndices.contains(1))

        // 6B: Offline zero-source search honestly reports FAILED
        val failStatuses = mutableMapOf<String, AgentTaskStatus>()
        val failExecutor = SwarmExecutor(
            searchFn = { emptyList<WebSource>() to emptyList() },
            generateFn = { _, _, _, _ -> "Offline answer." to 20.0 }
        )
        val failRes = failExecutor.execute(okWorkers, onTelemetry = { list -> list.forEach { failStatuses[it.id] = it.status } })
        assertTrue(failRes.searchFailed)
        assertEquals(AgentTaskStatus.FAILED, failStatuses["w_res"])
    }

    @Test
    fun sim07_endUserSiriAiToolsNotificationsAndEofRecovery() {
        // Unclosed <tool_call> at EOF recovers cleanly
        val eofCalls = ToolCallEngine.parseToolCalls(
            """<tool_call>{"name":"create_calendar_event","arguments":{"title":"Dentist","start_iso":"2026-12-31T10:00"}}"""
        )
        assertEquals(1, eofCalls.size)
        assertEquals("create_calendar_event", eofCalls[0].name)

        // GBNF grammar includes write-capable tools
        val gbnf = GbnfGrammarLibrary.buildToolCallGrammar(listOf("create_calendar_event", "draft_sms", "create_reminder", "read_notifications"))
        assertTrue(gbnf.contains("create_calendar_event"))
        assertTrue(gbnf.contains("read_notifications"))

        // NotificationContextBridge filters password managers & returns newest first
        NotificationContextBridge.clear()
        assertTrue(NotificationContextBridge.isDeniedPackage("com.agilebits.onepassword"))
        assertTrue(NotificationContextBridge.isDeniedPackage("com.bitwarden.mobile"))
        assertFalse(NotificationContextBridge.isDeniedPackage("com.google.android.apps.messaging"))

        val now = System.currentTimeMillis()
        NotificationContextBridge.push(LocalNotificationItem("com.google.android.apps.messaging", "Messages", now - 2000, "Alex", "Are we still on for lunch?", "msg"))
        NotificationContextBridge.push(LocalNotificationItem("com.google.android.apps.messaging", "Messages", now - 1000, "Dr. Smith", "Appointment confirmed at 3:30 PM", "msg"))
        val hits = NotificationContextBridge.queryRecent("appointment")
        assertEquals(1, hits.size)
        assertEquals("Dr. Smith", hits[0].title)
        val all = NotificationContextBridge.queryRecent("")
        assertEquals("Dr. Smith", all[0].title) // newest first
        NotificationContextBridge.clear()
    }

    @Test
    fun sim08_endUserInlineWidgetsRenderingAndTagStripping() {
        val raw = """
            Here is your quick summary.
            <blueocean_widget type="metric_grid" title="Phone Telemetry">
            {"metrics":[{"label":"Model","value":"Qwen3.5-2B","delta":"24 tok/s"},{"label":"RAM","value":"1.6 GB","delta":"Optimal"}]}
            </blueocean_widget>
            <blueocean_widget type="checklist" title="Trip Prep">
            {"items":[{"id":"1","text":"Pack charger","checked":true},{"id":"2","text":"Download offline maps","checked":false}]}
            </blueocean_widget>
            Let me know if you want changes.
        """.trimIndent()

        val (cleanedText, widgets) = InlineWidgetEngine.extractAndStrip(raw)
        assertEquals(2, widgets.size)
        assertTrue(widgets[0] is InlineWidgetSpec.MetricGrid)
        assertTrue(widgets[1] is InlineWidgetSpec.ActionChecklist)
        assertFalse("Raw widget tags must never leak to chat text", cleanedText.contains("<blueocean_widget"))
        assertTrue(cleanedText.contains("Here is your quick summary."))
    }

    @Test
    fun sim09_endUserVoiceModeThermalSafetyAndCodeFenceProtection() {
        // Voice call forces ThinkingLevel.OFF and disables Best-of-N
        val voicePlan = CognitiveOverlayEngine.routeAndPlan("Compare quantum computers in detail", ThinkingLevel.HIGH, isVoiceCall = true)
        assertEquals(ThinkingLevel.OFF, voicePlan.recommendedThinking)
        assertFalse(CognitiveOverlayEngine.shouldRunBestOfN(ThinkingLevel.HIGH, isVoiceCall = true, thermalBand = ThermalBand.NOMINAL))
        assertFalse(CognitiveOverlayEngine.shouldRunBestOfN(ThinkingLevel.HIGH, isVoiceCall = false, thermalBand = ThermalBand.HARD_THROTTLE))
        assertTrue(CognitiveOverlayEngine.shouldRunBestOfN(ThinkingLevel.HIGH, isVoiceCall = false, thermalBand = ThermalBand.NOMINAL))

        // Code blocks with repeated syntax never false-trip RepetitionGuard
        val validCode = """
            ```kotlin
            val a = listOf(1, 2, 3)
            val b = listOf(1, 2, 3)
            val c = listOf(1, 2, 3)
            ```
        """.trimIndent()
        assertFalse(RepetitionGuard.checkStreaming(validCode).tripped)

        // Both curated Gemma 4 E2B catalog models resolve cleanly
        assertNotNull(ModelCatalog.findById(ModelCatalog.BUNDLED_MODEL_ID))
        assertNotNull(ModelCatalog.findById(ModelCatalog.SMART_MODEL_ID))
    }
}
