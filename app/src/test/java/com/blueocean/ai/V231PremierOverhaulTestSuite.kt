package com.blueocean.ai

import com.blueocean.ai.engine.AgentTurnPipeline
import com.blueocean.ai.engine.ChatTemplate
import com.blueocean.ai.engine.ModelCatalog
import com.blueocean.ai.engine.PromptBuilder
import com.blueocean.ai.engine.ResponseCleaner
import com.blueocean.ai.engine.SessionMode
import com.blueocean.ai.engine.ThinkingLevel
import com.blueocean.ai.engine.ThreadTurn
import com.blueocean.ai.engine.ToolCallEngine
import com.blueocean.ai.engine.ToolExecutionResult
import com.blueocean.ai.hardware.SnapdragonGen
import com.blueocean.ai.search.SearchDecision
import com.blueocean.ai.search.WebSearchEngine
import com.blueocean.ai.ui.components.MarkdownBlockParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V231PremierOverhaulTestSuite {

    @Test
    fun gemma4PromptBuilderUsesCanonicalTurnTokensAndThinkingTag() {
        val voicePrompt = PromptBuilder.buildChatPrompt(
            userQuery = "Hey, what are you up to?",
            thinkingLevel = ThinkingLevel.LOW,
            isVoiceCall = true,
            chatTemplate = PromptBuilder.chatTemplateForModel(ModelCatalog.BUNDLED_MODEL_ID)
        )
        assertTrue(voicePrompt.contains("<|turn>system\n"))
        assertTrue(voicePrompt.contains("<|turn>user\n"))
        assertTrue(voicePrompt.endsWith("<|turn>model\n<|channel>thought\n<channel|>\n"))
        assertTrue(voicePrompt.contains("<turn|>\n"))
        assertFalse(voicePrompt.contains("<start_of_turn>"))
        assertFalse(voicePrompt.contains("<end_of_turn>"))
        assertFalse(voicePrompt.contains("<|think|>"))

        val thinkingPrompt = PromptBuilder.buildChatPrompt(
            userQuery = "Compare RISC-V and ARMv9 memory models.",
            thinkingLevel = ThinkingLevel.HIGH,
            isVoiceCall = false,
            chatTemplate = ChatTemplate.GEMMA4
        )
        assertTrue(thinkingPrompt.startsWith("<|turn>system\n<|think|>\n"))
        assertTrue(thinkingPrompt.endsWith("<|turn>model\n"))
    }

    @Test
    fun gemma4KvPrefixRemainsStableAcrossQueriesEvenWhenDynamicMemoriesChange() {
        val history = listOf(
            ThreadTurn("Hello", "Hi there, what's going on?"),
            ThreadTurn("I live in Seattle", "Got it, nice city.")
        )
        val p1 = PromptBuilder.buildChatPrompt(
            userQuery = "What should I wear?",
            thinkingLevel = ThinkingLevel.LOW,
            historyTurns = history,
            chatTemplate = ChatTemplate.GEMMA4,
            enableTools = true,
            memoriesBlock = "- User lives in Seattle"
        )
        val p2 = PromptBuilder.buildChatPrompt(
            userQuery = "And tomorrow?",
            thinkingLevel = ThinkingLevel.LOW,
            historyTurns = history,
            chatTemplate = ChatTemplate.GEMMA4,
            enableTools = true,
            memoriesBlock = "- Prefers light rain jackets"
        )
        val marker = "<|turn>user\nSaved User Memories"
        val prefix1 = p1.substringBefore(marker)
        val prefix2 = p2.substringBefore(marker)
        assertEquals(prefix1, prefix2)
        assertTrue(prefix1.contains("<|turn>system\n"))
        assertTrue(prefix1.contains("I live in Seattle"))
    }

    @Test
    fun gemma4ThoughtChannelAndControlTokensCleanProperlyWithLooseRecovery() {
        val streamingThought = "<|channel>thought\nLet me think about Seattle weather..."
        assertTrue(ResponseCleaner.isThinkingHidden(streamingThought, thinkingPreOpened = false))
        assertEquals("", ResponseCleaner.cleanForStreaming(streamingThought, thinkingPreOpened = false))

        val completed = "<|channel>thought\nChecked details.<channel|>Bring a light rain shell today.<turn|>"
        assertFalse(ResponseCleaner.isThinkingHidden(completed, thinkingPreOpened = false))
        assertEquals("Bring a light rain shell today.", ResponseCleaner.cleanForFinal(completed, thinkingPreOpened = false))

        // If a stream cuts off before closing <channel|>, loose fallback salvages the coherent tail
        val unclosed = "<|channel>thought\nLet's see.\nFinal Answer: Grab a rain jacket before heading out."
        assertEquals("", ResponseCleaner.cleanForFinal(unclosed, thinkingPreOpened = false))
        assertEquals("Grab a rain jacket before heading out.", ResponseCleaner.extractLooseFallback(unclosed, thinkingPreOpened = false))

        // Markdown display sanitization strips Gemma 4 delimiters cleanly
        val mdClean = MarkdownBlockParser.sanitizeForDisplay(
            "<|channel>thought\ninternal<channel|><|tool_call>call:web_search{query:<|\"|>news<|\"|>}<tool_call|>Here is your summary.<turn|>"
        )
        assertEquals("Here is your summary.", mdClean)
    }

    @Test
    fun gemma4NativeToolCallParsingAndFormattingRoundTrips() {
        val raw = """
            <|channel>thought
            Need live local weather.
            <channel|><|tool_call>call:web_search{query:<|"|>Seattle weather forecast<|"|>, type:<|"|>web<|"|>}<tool_call|>
        """.trimIndent()
        val parsed = ToolCallEngine.parseToolCalls(raw)
        assertEquals(1, parsed.size)
        assertEquals("web_search", parsed.first().name)
        assertEquals("Seattle weather forecast", parsed.first().arguments["query"])
        assertEquals("web", parsed.first().arguments["type"])

        val responseTurn = ToolCallEngine.formatToolResponsesTurn(
            listOf(ToolExecutionResult("web_search", "54F and light drizzle")),
            ChatTemplate.GEMMA4
        )
        assertEquals("<|tool_response>response:web_search{value:<|\"|>54F and light drizzle<|\"|>}<tool_response|>", responseTurn)

        val sanitized = AgentTurnPipeline.sanitizeRawTurnForToolContinuation("<|channel>thought\nChecking<turn|>")
        assertFalse(sanitized.contains("<turn|>"))
        assertTrue(sanitized.contains("<channel|>"))
    }

    @Test
    fun gauntletPromptsRespectModelChatTemplate() {
        val auditGemma = PromptBuilder.buildGauntletAuditPrompt(
            objective = "Build calculator",
            currentWork = "Done",
            cycle = 1,
            maxCycles = 3,
            chatTemplate = ChatTemplate.GEMMA4
        )
        assertTrue(auditGemma.contains("<|turn>system\n"))
        assertTrue(auditGemma.endsWith("<|turn>model\n<|channel>thought\n<channel|>\n"))
        assertFalse(auditGemma.contains("<|im_start|>"))

        val fixGemma = PromptBuilder.buildGauntletFixPrompt(
            objective = "Build calculator",
            previousWork = "Draft",
            auditFeedback = "DEFECTS_FOUND: 1. Missing divide-by-zero check",
            cycle = 2,
            chatTemplate = ChatTemplate.GEMMA4
        )
        assertTrue(fixGemma.contains("<|turn>system\n<|think|>\n"))
        assertTrue(fixGemma.endsWith("<|turn>model\n"))
        assertFalse(fixGemma.contains("<|im_start|>"))
    }

    @Test
    fun liveCameraVisualQuestionsNeverTriggerSpuriousWebSearch() {
        assertEquals(SearchDecision.NEVER_SEARCH, WebSearchEngine.classifySearchNeed("What do you see right now?"))
        assertEquals(SearchDecision.NEVER_SEARCH, WebSearchEngine.classifySearchNeed("What am I holding in front of me?"))
        assertEquals(SearchDecision.NEVER_SEARCH, WebSearchEngine.classifySearchNeed("Can you read this?"))
        assertEquals(SearchDecision.AUTO_SEARCH, WebSearchEngine.classifySearchNeed("What happened in the news today?"))
    }

    @Test
    fun snapdragonProfileExposesOptimalPrefillBatchThreads() {
        assertEquals(6, SnapdragonGen.SD_8_GEN_3.optimalDecodeThreads)
        assertEquals(8, SnapdragonGen.SD_8_GEN_3.optimalBatchThreads)
        assertEquals(8, SnapdragonGen.SD_8_ELITE.optimalBatchThreads)
        assertTrue(SnapdragonGen.SD_8_ELITE_EXTREME_GEN_6.optimalBatchSize >= 1024)
    }
}
