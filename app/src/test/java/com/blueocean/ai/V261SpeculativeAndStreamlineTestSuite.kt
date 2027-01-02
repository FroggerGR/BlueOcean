package com.blueocean.ai

import com.blueocean.ai.engine.ChatTemplate
import com.blueocean.ai.engine.PromptBuilder
import com.blueocean.ai.engine.SessionMode
import com.blueocean.ai.engine.ThinkingLevel
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V261SpeculativeAndStreamlineTestSuite {

    private fun readProjectFile(relPath: String): String {
        val candidates = listOf(File(relPath), File("app/$relPath"), File("../$relPath"))
        return (candidates.firstOrNull { it.exists() }
            ?: error("Could not locate $relPath")).readText()
    }

    @Test
    fun shadowTypingPrefillMatchesChatPromptByteForByte() {
        val draft = "Explain how Adreno OpenCL handles matrix multiplication"
        val warmupPrefix = PromptBuilder.buildChatWarmupPrefix(
            thinkingLevel = ThinkingLevel.OFF,
            sessionMode = SessionMode.CHAT,
            chatTemplate = ChatTemplate.GEMMA4,
            enableTools = true,
            includeScreenTools = false,
            enableMemoryTools = true,
            enableDeviceTools = true,
            customPersona = ""
        )
        val shadowPrompt = "$warmupPrefix<|turn>user\n$draft"
        val fullChatPrompt = PromptBuilder.buildChatPrompt(
            userQuery = draft,
            thinkingLevel = ThinkingLevel.OFF,
            sessionMode = SessionMode.CHAT,
            chatTemplate = ChatTemplate.GEMMA4,
            enableTools = true,
            includeScreenTools = false,
            enableMemoryTools = true,
            customPersona = ""
        )
        assertTrue(
            "Shadow typing prefill must be an exact byte-for-byte prefix of buildChatPrompt for 100% KV hit",
            fullChatPrompt.startsWith(shadowPrompt)
        )
    }

    @Test
    fun nativeJniHasLosslessNgramSpeculativeDecoderAndBatchGuard() {
        val jni = readProjectFile("src/main/cpp/blueocean_jni.cpp")
        assertTrue(jni.contains("struct BatchGuard"))
        assertTrue(jni.contains("int find_ngram_draft("))
        assertTrue(jni.contains("llama_batch_init("))
        assertTrue(jni.contains("llama_batch_free("))
        assertTrue(jni.contains("llama_memory_seq_rm(mem, 0, basePos + 1 + accepted, -1)"))
        assertTrue(jni.contains("llama_sampler_sample(sampler, g_ctx, nDraft)"))
    }

    @Test
    fun viewModelPreservesKvOnThinkingToggleAndLazyChatShadowPrefill() {
        val vm = readProjectFile("src/main/java/com/blueocean/ai/ui/BlueOceanViewModel.kt")
        assertTrue(
            "setThinkingLevel must only reload when growing context, never wiping Gemma-4 KV cache",
            vm.contains("if (targetCtx > BlueOceanCoreRuntime.loadedContextTokens)")
        )
        assertTrue(
            "Gemma-4 lazy chat must omit redundant toolFocusPrefix so shadow prefill hits 100% of KV",
            vm.contains("val useLazyGemmaChat = (chatTemplate == ChatTemplate.GEMMA4 && state.sessionMode == SessionMode.CHAT)")
        )
    }
}
