package com.blueocean.ai

import com.blueocean.ai.data.MemoryManager
import com.blueocean.ai.engine.AgentTurnPipeline
import com.blueocean.ai.engine.ChatTemplate
import com.blueocean.ai.engine.PromptBuilder
import com.blueocean.ai.engine.ResponseCleaner
import com.blueocean.ai.engine.ThinkingLevel
import com.blueocean.ai.engine.ToolCallEngine
import com.blueocean.ai.search.CitationVerifier
import com.blueocean.ai.search.WebSource
import com.blueocean.ai.ui.components.MarkdownBlockParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V262ZeroLagAndLeakFixTestSuite {

    private fun srcFile(rel: String): String {
        val candidates = listOf(
            File(rel),
            File("app/$rel"),
            File("FroggerGR/BlueOcean/app/$rel")
        )
        return candidates.first { it.exists() }.readText()
    }

    @Test
    fun zeroThoughtLeakAcrossBareThoughtTagsAndLooseFallback() {
        // 1. Bare "thought\n" header at start should never leak while streaming or in final clean
        val bareStreaming = "thought\nThe user is asking a math question."
        assertTrue(ResponseCleaner.isThinkingHidden(bareStreaming, thinkingPreOpened = false))
        assertEquals("", ResponseCleaner.cleanForStreaming(bareStreaming, thinkingPreOpened = false))
        assertEquals("", ResponseCleaner.cleanForFinal(bareStreaming, thinkingPreOpened = false))

        // 2. Partial prefix holdback for split streaming chunks ("<tho", "thought", "<chan")
        assertEquals("", ResponseCleaner.cleanForStreaming("<tho", thinkingPreOpened = false))
        assertEquals("", ResponseCleaner.cleanForStreaming("thought", thinkingPreOpened = false))
        assertEquals("Hello", ResponseCleaner.cleanForStreaming("Hello<chan", thinkingPreOpened = false))

        // 3. Thinking Process with numbered planning lines must strip completely
        val metaPlan = """
            Thinking Process:
            1. Analyze the user's request.
            2. Keep it concise.

            Paris is the capital of France.
        """.trimIndent()
        assertEquals("Paris is the capital of France.", ResponseCleaner.cleanForFinal(metaPlan, thinkingPreOpened = false))

        // 4. <thought> and <reasoning> variants + MarkdownBlockParser delegation
        val altTags = "<thought>Private scratch</thought><reasoning>Also private</reasoning>Final Answer Text"
        assertEquals("Final Answer Text", ResponseCleaner.cleanForFinal(altTags, thinkingPreOpened = false))
        assertEquals("Final Answer Text", ResponseCleaner.cleanForSpeech(altTags))
        assertEquals("Final Answer Text", MarkdownBlockParser.sanitizeForDisplay(altTags))

        // 5. extractLooseFallback never leaks untagged private thoughts without Final Answer pivot
        val onlyThoughts = "<|channel>thought\nLet me double check what tools to invoke. Maybe I should search."
        assertEquals("", ResponseCleaner.extractLooseFallback(onlyThoughts, thinkingPreOpened = false))
        val withPivot = "<|channel>thought\nChecking details.\nFinal Answer: Clear skies at 72°F."
        assertEquals("Clear skies at 72°F.", ResponseCleaner.extractLooseFallback(withPivot, thinkingPreOpened = false))

        // 6. AgentTurnPipeline closes <thought> and <reasoning> blocks cleanly
        val unclosed = "<thought>\nstep 1<reasoning>\nstep 2"
        val closed = AgentTurnPipeline.sanitizeRawTurnForToolContinuation(unclosed)
        assertTrue(closed.contains("</thought>"))
        assertTrue(closed.contains("</reasoning>"))
    }

    @Test
    fun memoryValidationToolsAndCitationWhitespaceFixesHold() {
        // 1. MemoryManager catches >300 chars BEFORE truncation
        val over300 = "Remember " + "x".repeat(320)
        val rejection = MemoryManager.validateForSave(over300, allowLongImport = false)
        assertEquals("Memory exceeds 300-character limit.", rejection)

        // 2. device_info included in lazy device category
        val deviceCat = ToolCallEngine.formatToolsForCategory("device", chatTemplate = ChatTemplate.GEMMA4)
        assertTrue(deviceCat.contains("device_info"))

        // 3. Gemma native string escape handling + flexible time parsing
        val parsed = ToolCallEngine.parseToolCalls(
            """<|tool_call>call:create_file{name:"note.txt",content:"line1\nline2\tindented"}<tool_call|>"""
        )
        assertEquals(1, parsed.size)
        assertEquals("line1\nline2\tindented", parsed.first().arguments["content"])
        assertEquals(90, ToolCallEngine.parseFlexibleSeconds(null, "1.5 minutes", null))

        // 4. CitationVerifier preserves indentation inside fenced code blocks
        val mdWithCode = "Result [1] and bad [99].\n```kotlin\nfun f() {\n    val x = 1\n}\n```"
        val verified = CitationVerifier.verify(
            mdWithCode,
            listOf(WebSource(1, "Src", "https://example.com", "example.com", "snip", "full", "Bing"))
        )
        assertTrue(verified.sanitizedText.contains("    val x = 1"))
        assertFalse(verified.sanitizedText.contains("[99]"))
    }

    @Test
    fun zeroLagJniCoreRuntimeViewModelAndUiInvariantsPresent() {
        val jni = srcFile("src/main/cpp/blueocean_jni.cpp")
        val generateStreamBody = jni.substringAfter("int generate_stream_internal(")
            .substringBefore("int warmup_prefix_internal(")
        assertTrue(generateStreamBody.contains("llama_n_batch(g_ctx)"))
        assertFalse("generate_stream_internal must not hard-clamp nBatch to 128", generateStreamBody.contains("llama_n_batch(g_ctx)), 128"))
        assertTrue("nativeSaveKvState must rename atomically via .tmp", jni.contains("tmpPath"))
        assertTrue("g_last_kv_prefix_hits must be atomic", jni.contains("std::atomic<int> g_last_kv_prefix_hits"))

        val runtime = srcFile("src/main/java/com/blueocean/ai/engine/BlueOceanCoreRuntime.kt")
        assertTrue(runtime.contains("fun markOpenClInferenceSucceeded()"))
        assertTrue(runtime.contains("suspend fun loadCustomModel("))

        val vm = srcFile("src/main/java/com/blueocean/ai/ui/BlueOceanViewModel.kt")
        assertTrue(vm.contains("pendingMemoryUsageIds"))
        assertTrue(vm.contains("voiceEngine.armInterruptListeningForThinking()"))
        assertFalse("Voice Call recovery must not call extractLooseFallback", vm.contains("extractLooseFallback"))

        val spatial = srcFile("src/main/java/com/blueocean/ai/ui/motion/Spatial3D.kt")
        assertTrue(spatial.contains("gyroState: androidx.compose.runtime.State<GyroParallax>"))

        val buildGradle = srcFile("build.gradle.kts")
        assertTrue(buildGradle.contains("?: 27"))
        assertTrue(buildGradle.contains("?: \"2.6.2-internal\""))
    }
}
