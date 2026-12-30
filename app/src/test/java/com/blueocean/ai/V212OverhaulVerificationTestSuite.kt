package com.blueocean.ai

import com.blueocean.ai.agent.NeonAgentOrchestrator
import com.blueocean.ai.agent.NeonCommand
import com.blueocean.ai.assistant.CircleToSearchOverlayView
import com.blueocean.ai.engine.ChatTemplate
import com.blueocean.ai.engine.FileArtifactEngine
import com.blueocean.ai.engine.PromptBuilder
import com.blueocean.ai.engine.ResponseCleaner
import com.blueocean.ai.engine.SessionMode
import com.blueocean.ai.engine.ThinkingLevel
import com.blueocean.ai.engine.ThreadTurn
import com.blueocean.ai.search.SearchDecision
import com.blueocean.ai.search.WebSearchEngine
import com.blueocean.ai.ui.BlueOceanViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V212OverhaulVerificationTestSuite {

    @Test
    fun smallTalkNeverTriggersWebSearch() {
        val phrases = listOf(
            "what's up with you",
            "what's up with you?",
            "Hey, what's going on with you?",
            "how's it going",
            "how are you doing today",
            "tell me about yourself"
        )
        for (p in phrases) {
            assertEquals("Expected NEVER_SEARCH for '$p'", SearchDecision.NEVER_SEARCH, WebSearchEngine.classifySearchNeed(p))
        }
    }

    @Test
    fun taskModeBalancesTextVsFilesAndDoesNotHijackPlainPromptsIntoSwarm() {
        // Plain multi-part Q&A should NOT hijack into Swarm
        val cmd = NeonAgentOrchestrator.parseCommand("compare Kotlin and Swift and summarize the pros")
        assertTrue("Multi-part comparison should stay StandardAsk, not hijack into Swarm", cmd is NeonCommand.StandardAsk)

        // Plain code snippet in Task Mode should NOT be ripped out as a file unless user asked for a file
        val snippetReply = "Use this helper:\n```kotlin\nfun add(a: Int, b: Int) = a + b\n```"
        val (_, specs) = FileArtifactEngine.parseSpecs(snippetReply, "how do I add two numbers in kotlin", isTaskMode = true)
        assertTrue("Plain snippet in Task Mode must stay inline unless user requested a file", specs.isEmpty())
    }

    @Test
    fun toolCallContinuationSanitizationAndFinalCleanerNeverProduceBlankProse() {
        val raw = "<think>Checking.\n<tool_call>{\"name\":\"calculate\",\"arguments\":{\"expression\":\"2+2\"}}</tool_call><|im_end|>"
        val sanitized = BlueOceanViewModel.sanitizeRawTurnForToolContinuation(raw)
        assertFalse(sanitized.endsWith("<|im_end|>"))
        assertTrue(sanitized.contains("</think>"))

        // Stray unclosed <tool_call> mention in prose must not wipe the rest of cleanForFinal
        val prose = "You can inspect <tool_call> tags in the log. The final answer is 42."
        val cleaned = ResponseCleaner.cleanForFinal(prose)
        assertTrue(cleaned.contains("42"))
    }

    @Test
    fun circleToSearchBitmapCropMatrixClampsAndScalesAccurately() {
        val crop = CircleToSearchOverlayView.computeBitmapCropRect(
            boundsLeft = 100f,
            boundsTop = 200f,
            boundsRight = 500f,
            boundsBottom = 600f,
            viewWidth = 1000,
            viewHeight = 2000,
            bmpWidth = 1080,
            bmpHeight = 2160
        )
        assertNotNull(crop)
        assertEquals(108, crop!!.left)
        assertEquals(216, crop.top)
        assertEquals(432, crop.width)
        assertEquals(432, crop.height)
    }

    @Test
    fun kvPrefixRemainsIdenticalAcrossTurns1To3() {
        val t1 = ThreadTurn("Hi", "Hey there! How can I help?")
        val t2 = ThreadTurn("What is 2+2?", "It's 4.")

        val p1 = PromptBuilder.buildChatPrompt(
            userQuery = "Hi",
            thinkingLevel = ThinkingLevel.LOW,
            sessionMode = SessionMode.CHAT,
            historyTurns = emptyList(),
            chatTemplate = ChatTemplate.CHATML,
            enableTools = true
        )
        val p2 = PromptBuilder.buildChatPrompt(
            userQuery = "What is 2+2?",
            thinkingLevel = ThinkingLevel.LOW,
            sessionMode = SessionMode.CHAT,
            historyTurns = listOf(t1),
            chatTemplate = ChatTemplate.CHATML,
            enableTools = true
        )
        val p3 = PromptBuilder.buildChatPrompt(
            userQuery = "And 3+3?",
            thinkingLevel = ThinkingLevel.LOW,
            sessionMode = SessionMode.CHAT,
            historyTurns = listOf(t1, t2),
            chatTemplate = ChatTemplate.CHATML,
            enableTools = true
        )

        val sysEnd1 = p1.indexOf("<|im_end|>")
        val sysEnd2 = p2.indexOf("<|im_end|>")
        val sysEnd3 = p3.indexOf("<|im_end|>")
        assertTrue(sysEnd1 > 0)
        assertEquals(p1.substring(0, sysEnd1), p2.substring(0, sysEnd2))
        assertEquals(p2.substring(0, sysEnd2), p3.substring(0, sysEnd3))

        // Entire Turn-1 + calibration + system prefix inside p2 must be an exact prefix of p3
        val turn2UserMarker = p2.indexOf("<|im_start|>user\nNew message")
        assertTrue(turn2UserMarker > sysEnd2)
        assertTrue("Turn 2 prefix must match Turn 3 prefix byte-for-byte", p3.startsWith(p2.substring(0, turn2UserMarker)))
    }
}
