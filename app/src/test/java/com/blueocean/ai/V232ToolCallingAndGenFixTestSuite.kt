package com.blueocean.ai

import com.blueocean.ai.engine.AgentTurnPipeline
import com.blueocean.ai.engine.ChatTemplate
import com.blueocean.ai.engine.PromptBuilder
import com.blueocean.ai.engine.ToolCallEngine
import com.blueocean.ai.engine.ToolExecutionResult
import com.blueocean.ai.search.SearchDecision
import com.blueocean.ai.search.WebSearchEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V232ToolCallingAndGenFixTestSuite {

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
    fun jniCancelNeverPoisonsNextGenerationAndStopsOnToolResponse() {
        val cpp = readProjectFile("src/main/cpp/blueocean_jni.cpp")
        assertFalse(
            "nativeCancelGeneration / nativeUnloadModel must store g_active_gen_id (never + 1) so future turns are never pre-cancelled",
            cpp.contains("g_cancel_gen_id.store(g_active_gen_id.load(std::memory_order_acquire) + 1")
        )
        assertTrue(cpp.contains("g_cancel_gen_id.store(g_active_gen_id.load(std::memory_order_acquire), std::memory_order_release)"))
        assertTrue(cpp.contains("\"<|tool_response>\""))
        assertTrue(cpp.contains("\"<tool_response>\""))

        val bridge = readProjectFile("src/main/java/com/blueocean/ai/engine/NativeLlamaBridge.kt")
        assertTrue(bridge.contains("if (!completedNormally) cancel()"))
    }

    @Test
    fun phoneIntegrationFlowsRouteThroughAiToolCallingWithoutPredefinedScripts() {
        val vm = readProjectFile("src/main/java/com/blueocean/ai/ui/BlueOceanViewModel.kt")
        assertFalse(
            "Voice Call & Chat must let the AI model decide phone tool calls instead of intercepting with tryFastPathDeviceCommand",
            vm.contains("tryFastPathDeviceCommand(")
        )

        val svc = readProjectFile("src/main/java/com/blueocean/ai/assistant/BlueOceanAssistantServices.kt")
        assertFalse(
            "Assistant overlay must let the AI model decide screen_action tool calls instead of intercepting with parseRequestedAction",
            svc.contains("parseRequestedAction(")
        )
    }

    @Test
    fun gemma4AndChatMlEmitNativeToolDeclarationsAndIntraTurnContinuation() {
        val gemmaPrompt = PromptBuilder.buildChatPrompt(
            userQuery = "Turn on my flashlight",
            thinkingLevel = com.blueocean.ai.engine.ThinkingLevel.LOW,
            isVoiceCall = true,
            chatTemplate = ChatTemplate.GEMMA4,
            enableTools = true,
            includeScreenTools = true
        )
        assertTrue(gemmaPrompt.contains("<|tool>declaration:toggle_flashlight{"))
        assertTrue(gemmaPrompt.contains("<|tool>declaration:make_phone_call{"))
        assertTrue(gemmaPrompt.contains("<|tool>declaration:set_timer{"))
        assertTrue(gemmaPrompt.contains("<|tool>declaration:set_alarm{"))
        assertTrue(gemmaPrompt.contains("<|tool>declaration:screen_action{"))
        assertFalse(gemmaPrompt.contains("<tools>"))

        val rawGemmaToolCall = "<|tool_call>call:toggle_flashlight{enabled:true}<tool_call|><|tool_response>"
        val parsedGemma = ToolCallEngine.parseToolCalls(rawGemmaToolCall)
        assertEquals(1, parsedGemma.size)
        assertEquals("toggle_flashlight", parsedGemma.first().name)
        assertEquals("true", parsedGemma.first().arguments["enabled"])

        val contGemma = AgentTurnPipeline.appendToolContinuation(
            currentPrompt = gemmaPrompt,
            rawRound = rawGemmaToolCall,
            results = listOf(ToolExecutionResult("toggle_flashlight", "Flashlight turned ON.")),
            template = ChatTemplate.GEMMA4
        )
        assertTrue(contGemma.endsWith("<|tool_call>call:toggle_flashlight{enabled:true}<tool_call|><|tool_response>response:toggle_flashlight{value:<|\"|>Flashlight turned ON.<|\"|>}<tool_response|>"))

        val qwenPrompt = PromptBuilder.buildChatPrompt(
            userQuery = "Set a 5 minute timer",
            thinkingLevel = com.blueocean.ai.engine.ThinkingLevel.LOW,
            chatTemplate = ChatTemplate.CHATML,
            enableTools = true
        )
        assertTrue(qwenPrompt.contains("<tools>\n"))
        assertTrue(qwenPrompt.contains("\"name\":\"set_timer\""))
        assertTrue(qwenPrompt.contains("<function=example_function_name>"))
    }

    @Test
    fun flexibleCalendarTimeParserAndPhoneSearchGuardWorkCleanly() {
        assertEquals(1798750800000L, ToolCallEngine.parseFlexibleEpochMs("1798750800000"))
        assertNotNull(ToolCallEngine.parseFlexibleEpochMs("2026-12-31T15:30"))
        assertNotNull(ToolCallEngine.parseFlexibleEpochMs("tomorrow 3:30 pm"))
        assertNotNull(ToolCallEngine.parseFlexibleEpochMs("14:00"))

        assertEquals(SearchDecision.NEVER_SEARCH, WebSearchEngine.classifySearchNeed("Turn on my flashlight"))
        assertEquals(SearchDecision.NEVER_SEARCH, WebSearchEngine.classifySearchNeed("What's on my calendar today?"))
        assertEquals(SearchDecision.NEVER_SEARCH, WebSearchEngine.classifySearchNeed("Set an alarm for 7am today"))
        assertEquals(SearchDecision.NEVER_SEARCH, WebSearchEngine.classifySearchNeed("What time is it right now?"))
        assertEquals(SearchDecision.NEVER_SEARCH, WebSearchEngine.classifySearchNeed("Pause the music"))
    }
}
