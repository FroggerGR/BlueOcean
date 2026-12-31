package com.blueocean.ai.engine

import com.blueocean.ai.data.BlueOceanDb
import com.blueocean.ai.data.MemoryManager
import com.blueocean.ai.data.MemorySaveOutcome

/**
 * Shared agent-turn utilities used across BlueOceanViewModel (Chat & Voice),
 * BlueOceanAssistantServices (System Overlay), and SwarmBackgroundWorker so every surface
 * enforces identical tool-continuation sanitization, citation verification, and explicit
 * memory-save guarantees.
 */
object AgentTurnPipeline {

    /**
     * Cleans raw assistant turn text before appending tool responses in multi-round loops:
     * strips trailing EOG tokens and closes any unclosed <think> block so continuation never corrupts KV state.
     */
    fun sanitizeRawTurnForToolContinuation(rawRound: String): String {
        var cleaned = rawRound
            .replace("<|im_end|>", "")
            .replace("<|eot_id|>", "")
            .replace("<end_of_turn>", "")
            .replace("<turn|>", "")
            .replace("<|turn>model", "")
            .replace("<|turn>user", "")
            .replace(Regex("<\\|?tool_response>[\\s\\S]*$", RegexOption.IGNORE_CASE), "")
            .trimEnd()
        val openXmlCount = Regex("<think>", RegexOption.IGNORE_CASE).findAll(cleaned).count()
        val closeXmlCount = Regex("</think>", RegexOption.IGNORE_CASE).findAll(cleaned).count()
        if (openXmlCount > closeXmlCount) {
            cleaned += "\n</think>"
        }
        val openGemmaCount = Regex("<\\|channel>thought\\b", RegexOption.IGNORE_CASE).findAll(cleaned).count()
        val closeGemmaCount = Regex("<channel\\|>", RegexOption.IGNORE_CASE).findAll(cleaned).count()
        if (openGemmaCount > closeGemmaCount) {
            cleaned += "\n<channel|>"
        }
        return cleaned
    }

    /**
     * Appends the assistant's tool call round plus tool responses using each model family's
     * native continuation structure (intra-turn for Gemma 4; role-switched for ChatML/Llama 3).
     */
    fun appendToolContinuation(
        currentPrompt: String,
        rawRound: String,
        results: List<ToolExecutionResult>,
        template: ChatTemplate
    ): String {
        val cleanedRaw = sanitizeRawTurnForToolContinuation(rawRound)
        val formattedResponses = ToolCallEngine.formatToolResponsesTurn(results, template)
        return when (template) {
            ChatTemplate.GEMMA4 -> currentPrompt + cleanedRaw + formattedResponses
            ChatTemplate.CHATML, ChatTemplate.LLAMA3 -> {
                val turnEnd = PromptBuilder.assistantTurnEndToken(template)
                val nextStart = PromptBuilder.assistantTurnStartToken(template, preOpenThink = false)
                currentPrompt + cleanedRaw + turnEnd + formattedResponses + nextStart
            }
        }
    }

    /**
     * Guarantees that explicit user requests like "Remember that I prefer Kotlin" ALWAYS persist
     * to SQLite even if a compact 1.7B-2B model omits the save_memory tool call.
     */
    fun ensureExplicitMemorySavedIfMissed(
        db: BlueOceanDb,
        userMessage: String,
        toolMemoryEventsAlreadyRecorded: Boolean,
        memoryEnabled: Boolean,
        sourceChatId: Long? = null
    ): String? {
        if (!memoryEnabled || toolMemoryEventsAlreadyRecorded) return null
        val extracted = MemoryManager.extractFallbackMemoryFromExplicitIntent(userMessage) ?: return null
        return when (val outcome = db.saveMemory(content = extracted, source = "auto_intent", sourceChatId = sourceChatId)) {
            is MemorySaveOutcome.Saved -> "Saved memory: ${outcome.memory.content}"
            is MemorySaveOutcome.AlreadyExists -> null
            is MemorySaveOutcome.SimilarExists -> null
            is MemorySaveOutcome.Rejected -> null
        }
    }
}
