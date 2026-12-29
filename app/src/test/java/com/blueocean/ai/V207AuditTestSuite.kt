package com.blueocean.ai

import com.blueocean.ai.engine.ChatTemplate
import com.blueocean.ai.engine.PromptBuilder
import com.blueocean.ai.ui.BlueOceanViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V207AuditTestSuite {

    @Test
    fun continuationAndRecoveryPromptsRespectLlama3Template() {
        val cont = PromptBuilder.buildContinuationPrompt(
            userQuery = "Explain quantum tunneling",
            soFarText = "Quantum tunneling happens when",
            chatTemplate = ChatTemplate.LLAMA3
        )
        assertTrue(cont.contains("<|start_header_id|>system<|end_header_id|>"))
        assertTrue(cont.contains("<|start_header_id|>assistant<|end_header_id|>"))
        assertFalse("Llama3 continuation must not emit ChatML tags", cont.contains("<|im_start|>"))

        val recovery = PromptBuilder.buildThinkingToAnswerPrompt(
            userQuery = "What is the weather?",
            thinkingNotes = "Need to answer concisely.",
            isVoiceCall = true,
            chatTemplate = ChatTemplate.LLAMA3
        )
        assertTrue(recovery.contains("<|start_header_id|>assistant<|end_header_id|>"))
        assertFalse("Llama3 recovery must not emit ChatML tags", recovery.contains("<|im_start|>"))
    }

    @Test
    fun joinContinuationChunksPreservesWordBoundaries() {
        assertEquals(
            "The capital of France is Paris.",
            BlueOceanViewModel.joinContinuationChunks("The capital of France is", "Paris.")
        )
        assertEquals(
            "First sentence. Second sentence.",
            BlueOceanViewModel.joinContinuationChunks("First sentence.", "Second sentence.")
        )
        assertEquals(
            "Hello, world!",
            BlueOceanViewModel.joinContinuationChunks("Hello,", "world!")
        )
        assertEquals(
            "Done.",
            BlueOceanViewModel.joinContinuationChunks("Done", ".")
        )
    }
}
