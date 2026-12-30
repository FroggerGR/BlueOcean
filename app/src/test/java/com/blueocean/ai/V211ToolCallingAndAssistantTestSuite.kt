package com.blueocean.ai

import android.graphics.RectF
import com.blueocean.ai.assistant.ScreenAction
import com.blueocean.ai.assistant.ScreenInteractionBridge
import com.blueocean.ai.assistant.ScreenNodeBox
import com.blueocean.ai.engine.CanvasPreviewEngine
import com.blueocean.ai.engine.ChatTemplate
import com.blueocean.ai.engine.ParsedToolCall
import com.blueocean.ai.engine.PromptBuilder
import com.blueocean.ai.engine.ResponseCleaner
import com.blueocean.ai.engine.ThinkingLevel
import com.blueocean.ai.engine.ToolCallEngine
import com.blueocean.ai.search.SearchConfig
import com.blueocean.ai.search.WebSearchEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V211ToolCallingAndAssistantTestSuite {

    @Test
    fun parsesBothHermesJsonAndLfm3XmlToolCalls() {
        val hermes = """
            <think>I should check the latest news.</think>
            <tool_call>{"name": "web_search", "arguments": {"query": "SpaceX Starship", "type": "news"}}</tool_call>
        """.trimIndent()
        val hCalls = ToolCallEngine.parseToolCalls(hermes)
        assertEquals(1, hCalls.size)
        assertEquals("web_search", hCalls[0].name)
        assertEquals("SpaceX Starship", hCalls[0].arguments["query"])
        assertEquals("news", hCalls[0].arguments["type"])

        val xml = """
            <tool_call><function=calculate><parameter=expression>(12 + 8) * 3</parameter></function></tool_call>
        """.trimIndent()
        val xCalls = ToolCallEngine.parseToolCalls(xml)
        assertEquals(1, xCalls.size)
        assertEquals("calculate", xCalls[0].name)
        assertEquals("(12 + 8) * 3", xCalls[0].arguments["expression"])

        val lfmWrapped = "<|tool_call_start|>{\"name\":\"fetch_url\",\"arguments\":{\"url\":\"https://example.com\"}}<|tool_call_end|>"
        val lCalls = ToolCallEngine.parseToolCalls(lfmWrapped)
        assertEquals(1, lCalls.size)
        assertEquals("fetch_url", lCalls[0].name)
        assertEquals("https://example.com", lCalls[0].arguments["url"])
    }

    @Test
    fun ignoresToolCallsInsideClosedThinkAndStripsFromStreamingAndFinal() {
        val insideThink = "<think>Maybe <tool_call>{\"name\":\"calculate\",\"arguments\":{\"expression\":\"1+1\"}}</tool_call></think>Answer is 2."
        assertTrue(ToolCallEngine.parseToolCalls(insideThink).isEmpty())

        val streamingWithTool = "Sure, checking now. <tool_call>{\"name\":\"web_search\",\"arguments\":{\"query\":\"weather\"}}</tool_call>"
        assertEquals("Sure, checking now.", ResponseCleaner.cleanForStreaming(streamingWithTool))
        assertEquals("Sure, checking now.", ResponseCleaner.cleanForFinal(streamingWithTool))

        val partialTail = "Checking <tool_ca"
        assertEquals("Checking", ResponseCleaner.cleanForStreaming(partialTail))
    }

    @Test
    fun executesProgrammingAndScreenToolsDeterministically() = runBlocking {
        val engine = WebSearchEngine()
        val cfg = SearchConfig()

        val calcRes = ToolCallEngine.executeToolCall(
            ParsedToolCall("calculate", mapOf("expression" to "(12 + 8) * 3"), ""),
            engine,
            cfg
        )
        assertTrue(calcRes.resultSummary.contains("60.0"))

        val validJson = ToolCallEngine.validateCodeSnippet("json", """{"ok": true, "count": 3}""")
        assertTrue(validJson.startsWith("VALID:"))
        val badJson = ToolCallEngine.validateCodeSnippet("json", """{"ok": true, """)
        assertTrue(badJson.startsWith("DEFECT_FOUND:"))

        val badKotlin = ToolCallEngine.validateCodeSnippet("kotlin", "fun test() { val x = listOf(1, 2 ")
        assertTrue(badKotlin.startsWith("DEFECT_FOUND:"))

        val fileRes = ToolCallEngine.executeToolCall(
            ParsedToolCall("create_file", mapOf("filename" to "../demo.py", "content" to "print('hi')"), ""),
            engine,
            cfg
        )
        assertEquals("demo.py", fileRes.createdFile?.fileName)

        val screenRes = ToolCallEngine.executeToolCall(
            ParsedToolCall("screen_action", mapOf("action" to "open_app", "target" to "Spotify"), ""),
            engine,
            cfg
        )
        assertEquals(ScreenAction.OpenApp("Spotify"), screenRes.proposedScreenAction)
    }

    @Test
    fun promptBuilderIncludesToolsAndFormatsResponsesForChatMlAndLlama3() {
        val chatMlPrompt = PromptBuilder.buildChatPrompt(
            userQuery = "What is 19 * 43?",
            thinkingLevel = ThinkingLevel.LOW,
            enableTools = true,
            includeScreenTools = true,
            chatTemplate = ChatTemplate.CHATML
        )
        assertTrue(chatMlPrompt.contains("# Tools"))
        assertTrue(chatMlPrompt.contains("screen_action"))
        assertTrue(chatMlPrompt.contains("validate_code"))

        val respTurn = ToolCallEngine.formatToolResponsesTurn(
            listOf(com.blueocean.ai.engine.ToolExecutionResult("calculate", "19 * 43 = 817.0")),
            ChatTemplate.LLAMA3
        )
        assertTrue(respTurn.contains("<|start_header_id|>ipython<|end_header_id|>"))
        assertTrue(respTurn.contains("<tool_response>"))
    }

    @Test
    fun circleToSearchExtractsSpatialNodesAndParsesModernScreenCommands() {
        val boxes = listOf(
            ScreenNodeBox("Sony WH-1000XM5", left = 100, top = 400, right = 500, bottom = 460),
            ScreenNodeBox("$299.99", left = 100, top = 470, right = 260, bottom = 520),
            ScreenNodeBox("Footer Menu", left = 100, top = 1800, right = 500, bottom = 1900)
        )
        val circled = ScreenInteractionBridge.extractTextInRegion(80f, 380f, 520f, 530f, boxes)
        assertTrue(circled.contains("Sony WH-1000XM5"))
        assertTrue(circled.contains("$299.99"))
        assertFalse(circled.contains("Footer Menu"))

        assertEquals(ScreenAction.OpenApp("YouTube"), ScreenInteractionBridge.parseRequestedAction("open YouTube"))
        assertEquals(ScreenAction.LongClickText("Settings"), ScreenInteractionBridge.parseRequestedAction("long press Settings"))
        assertEquals(
            ScreenAction.TypeText("lofi beats", targetHint = "Search"),
            ScreenInteractionBridge.parseRequestedAction("type \"lofi beats\" into Search")
        )
        assertEquals(ScreenAction.SwipeLeft, ScreenInteractionBridge.parseRequestedAction("swipe left"))
    }

    @Test
    fun canvasSanitizerPreservesDoctypeAndKitHasSafetyFixes() {
        val doc = "<!DOCTYPE html><html><body><canvas id=\"c\"></canvas><script>BO.canvas('c');</script></body></html>"
        val out = CanvasPreviewEngine.sanitizeAndInjectKit(doc, "Demo")
        assertTrue(out.startsWith("<!DOCTYPE html>"))
        assertTrue(out.contains("Content-Security-Policy"))
        assertTrue(out.contains("getDock().appendChild(btn)"))
        assertTrue(out.contains("Math.max(4, Math.abs(o.step || 40))"))
    }
}
