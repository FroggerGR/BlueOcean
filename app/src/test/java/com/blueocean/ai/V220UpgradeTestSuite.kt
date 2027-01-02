package com.blueocean.ai

import com.blueocean.ai.engine.ChatTemplate
import com.blueocean.ai.engine.ModelCatalog
import com.blueocean.ai.engine.ModelInstaller
import com.blueocean.ai.engine.NativeLlamaBridge
import com.blueocean.ai.engine.PromptBuilder
import com.blueocean.ai.engine.ResponseCleaner
import com.blueocean.ai.engine.ThinkingLevel
import com.blueocean.ai.engine.ToolCallEngine
import com.blueocean.ai.engine.ToolExecutionResult
import com.blueocean.ai.voice.BargeInConfig
import com.blueocean.ai.voice.KokoroTextNormalizer
import com.blueocean.ai.voice.VoiceSpeechSegmenter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V220UpgradeTestSuite {

    @Test
    fun gemma4E2bIsDefaultModelAndLegacyQwen2bIsMigrated() {
        val spec = ModelCatalog.byId(ModelCatalog.BUNDLED_MODEL_ID)
        assertEquals("hauhau-gemma4-e2b-uncensored-q4_k_p", spec.id)
        assertEquals(3_450_277_824L, spec.exactBytes)
        assertEquals(3_450_277_824L, ModelInstaller.DEFAULT_MODEL_EXACT_BYTES)
        assertTrue(spec.downloadUrl.contains("HauhauCS/Gemma-4-E2B-Uncensored-HauhauCS-Aggressive"))
        assertFalse(ModelCatalog.isKnownModelId("hauhau-qwen3.5-2b-uncensored-q4_k_m"))
        assertEquals(ChatTemplate.GEMMA4, PromptBuilder.chatTemplateForModel(spec.id))
    }

    @Test
    fun gemma4ChatTemplateAndResponseCleanerHandleTurnTokensCleanly() {
        val prompt = PromptBuilder.buildChatPrompt(
            userQuery = "Explain quantum tunneling briefly.",
            thinkingLevel = ThinkingLevel.LOW,
            chatTemplate = ChatTemplate.GEMMA4
        )
        assertTrue(prompt.contains("<|turn>system\n"))
        assertTrue(prompt.contains("<|turn>user\n"))
        assertTrue(prompt.contains("<turn|>\n"))
        assertTrue(prompt.endsWith("<|turn>model\n<|channel>thought\n<channel|>\n"))

        val toolTurn = ToolCallEngine.formatToolResponsesTurn(
            listOf(ToolExecutionResult("make_phone_call", "Calling Mom now.")),
            ChatTemplate.GEMMA4
        )
        assertTrue(toolTurn.startsWith("<|tool_response>response:make_phone_call{value:"))
        assertTrue(toolTurn.endsWith("<tool_response|>"))

        val leaked = "Here is the answer.<turn|><|turn>model"
        val cleaned = ResponseCleaner.cleanForFinal(leaked, thinkingPreOpened = false)
        assertEquals("Here is the answer.", cleaned)
    }

    @Test
    fun voiceModeUsesNaturalHumanLengthAndInjectsLiveCameraFeed() {
        val prompt = PromptBuilder.buildChatPrompt(
            userQuery = "What am I looking at right now?",
            thinkingLevel = ThinkingLevel.LOW,
            isVoiceCall = true,
            screenContext = "Live Phone Camera Feed:\nObjects: Coffee Cup (92%)\nText: BlueOcean Roast",
            chatTemplate = ChatTemplate.GEMMA4
        )
        assertTrue(prompt.contains("4 to 8"))
        assertFalse(prompt.contains("1 to 3 short spoken sentences"))
        assertTrue(prompt.contains("Coffee Cup"))
        assertTrue(prompt.contains("BlueOcean Roast"))
    }

    @Test
    fun voiceSpeechSegmenterNeverSkipsWordsOnSanitizerShiftAndSplitsLongKokoroUtterances() {
        val segmenter = VoiceSpeechSegmenter()
        // Step 1: First sentence arrives with markdown link/citation that later collapses
        val step1 = "First sentence is crystal clear. Second sentence has extra words arriving"
        val out1 = segmenter.drainReady(step1)
        assertEquals(1, out1.size)
        assertEquals("First sentence is crystal clear.", out1[0].text)

        // Step 2: Earlier prefix shrinks slightly (e.g. punctuation/spacing edit) while streaming continues
        val step2 = "First sentence is crystal clear! Second sentence has extra words arriving smoothly. Third sentence finishes cleanly."
        val out2 = segmenter.drainReady(step2)
        val finalOut = segmenter.flushFinal(step2)
        val allText = (out1 + out2 + finalOut).joinToString(" ") { it.text }
        assertTrue("Second sentence must not be skipped: $allText", allText.contains("Second sentence has extra words arriving smoothly."))
        assertTrue("Third sentence must not be skipped: $allText", allText.contains("Third sentence finishes cleanly."))

        // Long sentence > 180 chars must be split into <=180-char chunks at clause boundaries with zero dropped words
        val longSentence = "When you run Gemma 4 on a Snapdragon 8 Elite phone, the per-layer embedding architecture keeps active compute around two billion parameters; meanwhile, the five billion total weights give you dramatically sharper reasoning, smoother voice conversation, and much better phone tool accuracy."
        val chunks = KokoroTextNormalizer.splitLongUtterance(longSentence)
        assertTrue("Expected >= 2 chunks for 280+ char sentence", chunks.size >= 2)
        assertTrue("Every chunk must stay within Kokoro 180-char safety floor", chunks.all { it.length <= KokoroTextNormalizer.MAX_KOKORO_CHARS })
        val rejoined = chunks.joinToString(" ")
        assertTrue(rejoined.contains("Snapdragon 8 Elite"))
        assertTrue(rejoined.contains("much better phone tool accuracy."))
    }

    @Test
    fun kokoroNormalizerSanitizesTypographyAndBargeInHas450msOnsetHold() {
        val normalized = KokoroTextNormalizer.normalizeForTts("It\u2019s 95% ready \u2014 fast & smooth\u2026")
        assertEquals("It's 95 percent ready, fast and smooth...", normalized)
        assertTrue(BargeInConfig.STARTUP_BLANKING_MS >= 450L)
    }

    @Test
    fun completePhoneControlSuiteAdvertisedAndParsed() {
        val promptBlock = ToolCallEngine.buildToolsPromptBlock(enableDeviceTools = true)
        val expectedTools = listOf(
            "make_phone_call",
            "draft_sms",
            "draft_email",
            "navigate_to",
            "open_app",
            "toggle_flashlight",
            "control_media",
            "set_volume",
            "open_system_settings",
            "create_calendar_event",
            "create_reminder",
            "read_notifications"
        )
        for (tool in expectedTools) {
            assertTrue(
                "Missing $tool in tools prompt block",
                promptBlock.contains("\"$tool\"") || promptBlock.contains("`$tool(")
            )
        }

        val callMom = ToolCallEngine.parseToolCalls(
            """<tool_call>{"name": "make_phone_call", "arguments": {"target": "Mom"}}</tool_call>"""
        )
        assertEquals(1, callMom.size)
        assertEquals("make_phone_call", callMom[0].name)
        assertEquals("Mom", callMom[0].arguments["target"])

        val nav = ToolCallEngine.parseToolCalls(
            """<tool_call>{"name": "navigate_to", "arguments": {"destination": "Huntsville Space Center", "mode": "driving"}}</tool_call>"""
        )
        assertEquals("navigate_to", nav[0].name)
        assertEquals("Huntsville Space Center", nav[0].arguments["destination"])

        val torch = ToolCallEngine.parseToolCalls(
            """<tool_call>{"name": "toggle_flashlight", "arguments": {"enabled": "true"}}</tool_call>"""
        )
        assertEquals("toggle_flashlight", torch[0].name)
        assertEquals("true", torch[0].arguments["enabled"])

        assertTrue(NativeLlamaBridge.CAP_BIG_CORE_AFFINITY != 0)
    }
}
