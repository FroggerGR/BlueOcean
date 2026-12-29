package com.blueocean.ai

import com.blueocean.ai.agent.NeonAgentOrchestrator
import com.blueocean.ai.agent.NeonCommand
import com.blueocean.ai.agent.SwarmExecutor
import com.blueocean.ai.agent.SwarmWorkerRole
import com.blueocean.ai.agent.WorkerExecutionLane
import com.blueocean.ai.data.AgentTaskStatus
import com.blueocean.ai.engine.CanvasKind
import com.blueocean.ai.engine.CanvasPreviewEngine
import com.blueocean.ai.engine.VoiceResponseSanitizer
import com.blueocean.ai.search.WebSource
import com.blueocean.ai.voice.DynamicPausePolicy
import com.blueocean.ai.voice.VoiceSpeechSegmenter
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class V209SwarmVoiceCanvasTestSuite {

    @Test
    fun dynamicPausePolicy_strictlyBoundedBetween200And900Ms() {
        val policy = DynamicPausePolicy(Random(42))
        val samples = listOf(
            Triple("Sure.", "And let's go.", false),
            Triple("The flight departed at midnight.", "Next, it crossed the Gulf.", false),
            Triple("Did you see the radar track?", "Here it is.", false),
            Triple("That worked great!", "Now look at this.", false),
            Triple("End of section one.", "New topic starts here.", true)
        )
        var contSum = 0L
        var paraSum = 0L
        val iterations = 100
        repeat(iterations) {
            for ((cur, next, isPara) in samples) {
                val ms = policy.nextPauseMs(cur, next, isPara)
                assertTrue("Pause $ms < 200ms", ms in 200L..900L)
                if (cur == "Sure.") contSum += ms
                if (isPara) paraSum += ms
            }
        }
        assertTrue("Continuation pauses should average lower than paragraph breaks", contSum < paraSum)
    }

    @Test
    fun voiceSpeechSegmenter_zeroSkippedWordsAcrossStreamingAndMarkdownShrinkage() {
        val seg = VoiceSpeechSegmenter()
        val emitted = mutableListOf<String>()

        // Simulate streaming chunks where a markdown link collapses mid-stream + abbreviations + trailing fragment
        val steps = listOf(
            "Dr. Smith checked U.S. radar at 3.14 a.m. in [Report](https://example.com/long-url",
            "Dr. Smith checked U.S. radar at 3.14 a.m. in [Report](https://example.com/long-url). Then J. K. confirmed v2.0.9 worked.

",
            "Dr. Smith checked U.S. radar at 3.14 a.m. in [Report](https://example.com/long-url). Then J. K. confirmed v2.0.9 worked.

Final unpunctuated trailing words"
        )
        for (raw in steps) {
            val clean = VoiceResponseSanitizer.sanitizeForSpeech(raw, preserveParagraphBreaks = true)
            emitted += seg.drainReady(clean).map { it.text }
        }
        val finalClean = VoiceResponseSanitizer.sanitizeForSpeech(steps.last(), preserveParagraphBreaks = true)
        emitted += seg.flushFinal(finalClean).map { it.text }

        val joined = emitted.joinToString(" ")
        assertTrue("Missing Dr. Smith: $joined", joined.contains("Dr. Smith"))
        assertTrue("Missing 3.14 a.m.: $joined", joined.contains("3.14 a.m."))
        assertTrue("Missing Report: $joined", joined.contains("Report"))
        assertTrue("Missing J. K.: $joined", joined.contains("J. K."))
        assertTrue("Missing v2.0.9: $joined", joined.contains("v2.0.9"))
        assertTrue("Missing final trailing words: $joined", joined.contains("Final unpunctuated trailing words"))
    }

    @Test
    fun voiceResponseSanitizer_keepsSingleDigitAndAlreadyCleanedSentences() {
        assertEquals("4", VoiceResponseSanitizer.sanitizeForSpeech("4"))
        val sentence = "I need to explain how the radar corridor works."
        val cleaned = VoiceResponseSanitizer.sanitizeForSpeech(sentence, alreadyCleaned = true)
        assertTrue("Valid sentence was swallowed: '$cleaned'", cleaned.contains("radar corridor"))
    }

    @Test
    fun swarmOrchestrator_detectsNaturalLanguageAndCanvasBenchmarkPrompt() {
        val benchmark = "please build a 2d animation showing US bomber planes striking cuba from lastnight. Do research as to when and where the planes came from and overlay them onto a map of the us and cuba. Theme it blue and minimal and allow a slidable time scale"
        val cmd = NeonAgentOrchestrator.parseCommand(benchmark)
        assertTrue("Expected Swarm command, got $cmd", cmd is NeonCommand.Swarm)

        val workers = NeonAgentOrchestrator.decomposeSwarmWorkers(benchmark)
        assertEquals(4, workers.size)
        assertEquals(SwarmWorkerRole.WEB_RESEARCH, workers[0].role)
        assertEquals(WorkerExecutionLane.IO_PARALLEL, workers[0].lane)
        assertEquals(SwarmWorkerRole.FACT_TIMELINE_EXTRACTOR, workers[1].role)
        assertEquals(WorkerExecutionLane.IO_PARALLEL, workers[1].lane)
        assertEquals(SwarmWorkerRole.CANVAS_BUILDER, workers[2].role)
        assertEquals(WorkerExecutionLane.LLM_SERIALIZED, workers[2].lane)
        assertEquals(SwarmWorkerRole.SYNTHESIS, workers[3].role)
        assertEquals(WorkerExecutionLane.LLM_SERIALIZED, workers[3].lane)
    }

    @Test
    fun swarmExecutor_runsParallelResearchAndSerializedLlmWithTelemetry() = runBlocking {
        val workers = NeonAgentOrchestrator.decomposeSwarmWorkers("deploy agents to research Cuba flight and build a map")
        val snapshots = mutableListOf<List<AgentTaskStatus>>()
        val executor = SwarmExecutor(
            searchFn = { q ->
                listOf(
                    WebSource(
                        index = 1,
                        title = "Barksdale AFB sortie report",
                        url = "https://example.org/report-${q.hashCode()}",
                        domain = "example.org",
                        snippet = "On Dec 28, 2026, bombers departed Barksdale AFB at 02:15 UTC.",
                        fullText = "On Dec 28, 2026, bombers departed Barksdale AFB at 02:15 UTC toward the Gulf."
                    )
                ) to emptyList()
            },
            generateFn = { worker, _, _, _ ->
                if (worker.role == SwarmWorkerRole.CANVAS_BUILDER) {
                    "<blueocean_canvas title=\"Map\"><canvas id=\"c\"></canvas><script>const x=1;</script></blueocean_canvas>" to 24.5
                } else {
                    "Summary complete." to 25.0
                }
            }
        )

        val result = executor.execute(
            workers = workers,
            onTelemetry = { states -> snapshots += states.map { it.status } }
        )

        assertTrue(result.sources.isNotEmpty())
        assertTrue(result.extractedFactsBlock.contains("Barksdale"))
        assertTrue(result.builderOutput.contains("<blueocean_canvas"))
        assertTrue(result.workers.all { it.status == AgentTaskStatus.VERIFIED })
        assertTrue(snapshots.size >= 4)
    }

    @Test
    fun canvasPreviewEngine_detectsSanitizesAndBuildsOfflineUsCubaMapWithSlider() {
        val benchmark = "please build a 2d animation showing US bomber planes striking cuba from lastnight. Do research as to when and where the planes came from and overlay them onto a map of the us and cuba. Theme it blue and minimal and allow a slidable time scale"
        val intent = CanvasPreviewEngine.detectCanvasIntent(benchmark)
        assertTrue(intent.isCanvasRequest)
        assertEquals(CanvasKind.MAP_TIMELINE, intent.kind)
        assertTrue(intent.needsResearch)
        assertTrue(intent.hasTimeSlider)
        assertEquals("blue", intent.theme)

        // Broken/truncated local LLM output with CDN tag must fall back cleanly to offline interactive map
        val brokenModelOut = "<script src=\"https://cdn.example.com/lib.js\"></script><script>function broken( {"
        val groundedSources = listOf(
            WebSource(1, "Airbase Update", "https://news.example.com/1", "news.example.com", "Aircraft launched from Whiteman and Barksdale.", "")
        )
        val payload = CanvasPreviewEngine.buildFallbackOrBestCanvas(brokenModelOut, benchmark, groundedSources)
        assertNotNull(payload)
        assertTrue(payload.usedFallback)
        assertTrue(payload.html.contains("Content-Security-Policy"))
        assertTrue(payload.html.contains("timeSlider"))
        assertTrue(payload.html.contains("WHITEMAN"))
        assertTrue(payload.html.contains("BARKSDALE"))
        assertTrue(payload.html.contains("SOURCE-GROUNDED BASES"))
        assertFalse(payload.html.contains("https://cdn.example.com"))

        // Offline fallback with zero sources must explicitly label routes illustrative
        val unverifiedPayload = CanvasPreviewEngine.buildFallbackOrBestCanvas("", benchmark, emptyList())
        assertTrue(unverifiedPayload.html.contains("ILLUSTRATIVE / UNVERIFIED ROUTES"))
    }
}
