package com.blueocean.ai

import com.blueocean.ai.engine.ChatTemplate
import com.blueocean.ai.engine.ModelCatalog
import com.blueocean.ai.engine.ModelInstaller
import com.blueocean.ai.engine.NativeLlamaBridge
import com.blueocean.ai.engine.PromptBuilder
import com.blueocean.ai.engine.SessionMode
import com.blueocean.ai.engine.ThinkingLevel
import com.blueocean.ai.engine.ToolCallEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V260SpeedUpgradeTestSuite {

    @Test
    fun twoModelCatalogDefaultsToGemma4E2BQ4AndOffersQ6Smart() {
        assertEquals(2, ModelCatalog.allModels.size)
        assertEquals("hauhau-gemma4-e2b-uncensored-q4_k_p", ModelCatalog.BUNDLED_MODEL_ID)
        assertEquals("hauhau-gemma4-e2b-uncensored-q6_k_p", ModelCatalog.SMART_MODEL_ID)
        assertEquals(3_450_277_824L, ModelInstaller.DEFAULT_MODEL_EXACT_BYTES)
        assertEquals("mtp-gemma-4-E2B-it-Q4_0.gguf", ModelCatalog.MTP_GEMMA4_E2B_FILE)

        val fast = ModelCatalog.byId(ModelCatalog.BUNDLED_MODEL_ID)
        val smart = ModelCatalog.byId(ModelCatalog.SMART_MODEL_ID)
        assertTrue(fast.fileName.contains("Q4_K_P"))
        assertTrue(smart.fileName.contains("Q6_K_P"))
        assertTrue(fast.sizeMb < smart.sizeMb)
    }

    @Test
    fun lazyToolDiscoveryShrinksSystemPromptAndExpandsCategoriesOnDemand() {
        val lazyBlock = ToolCallEngine.buildLazyToolsPromptBlock(chatTemplate = ChatTemplate.GEMMA4)
        val fullBlock = ToolCallEngine.buildToolsPromptBlock(chatTemplate = ChatTemplate.GEMMA4, lazyDiscovery = false)

        assertTrue("Lazy prompt must declare get_tools", lazyBlock.contains("declaration:get_tools"))
        assertTrue("Lazy prompt must be far smaller than full 28-tool catalog", lazyBlock.length * 4 < fullBlock.length)

        val webSchema = ToolCallEngine.formatToolsForCategory("web", chatTemplate = ChatTemplate.GEMMA4)
        assertTrue(webSchema.contains("web_search"))
        assertTrue(webSchema.contains("fetch_url"))

        val memSchema = ToolCallEngine.formatToolsForCategory("memory", chatTemplate = ChatTemplate.GEMMA4)
        assertTrue(memSchema.contains("save_memory"))
        assertTrue(memSchema.contains("recall_memories"))
    }

    @Test
    fun adaptiveZeroThinkPreservesKvPrefixAndClosesThoughtChannel() {
        assertEquals(ThinkingLevel.OFF, ThinkingLevel.fromName(null))
        assertEquals(ThinkingLevel.OFF, ThinkingLevel.fromName("unknown"))

        val offPrompt = PromptBuilder.buildChatPrompt(
            userQuery = "What is 2 + 2?",
            thinkingLevel = ThinkingLevel.OFF,
            sessionMode = SessionMode.CHAT,
            chatTemplate = ChatTemplate.GEMMA4
        )
        val highPrompt = PromptBuilder.buildChatPrompt(
            userQuery = "What is 2 + 2?",
            thinkingLevel = ThinkingLevel.HIGH,
            sessionMode = SessionMode.CHAT,
            chatTemplate = ChatTemplate.GEMMA4
        )

        // KV-cache stability: system prefix contains <|think|> in BOTH modes
        val offSysEnd = offPrompt.indexOf("<turn|>")
        val highSysEnd = highPrompt.indexOf("<turn|>")
        assertTrue(offSysEnd > 0 && highSysEnd > 0)
        assertEquals(offPrompt.substring(0, offSysEnd), highPrompt.substring(0, highSysEnd))
        assertTrue(offPrompt.substring(0, offSysEnd).contains("<|think|>\n"))

        // Zero-think closes thought channel explicitly so Gemma-4 cannot leak thoughts
        assertTrue(offPrompt.endsWith("<|turn>model\n<|channel>thought\n<channel|>\n"))
        assertTrue(highPrompt.endsWith("<|turn>model\n<|channel>thought\n"))
        assertFalse(highPrompt.endsWith("<channel|>\n"))
    }

    @Test
    fun nativeAndPackagingSpeedOptimizationsAreWired() {
        val jniFile = File("src/main/cpp/blueocean_jni.cpp").takeIf { it.exists() }
            ?: File("app/src/main/cpp/blueocean_jni.cpp")
        val jni = jniFile.readText()
        assertTrue(jni.contains("cp.swa_full = true"))
        assertTrue(jni.contains("tppDecode.strict_cpu = true"))
        assertTrue(jni.contains("tppDecode.poll = 100"))
        assertTrue(jni.contains("GGML_OPENCL_ADRENO_XMEM_GEMM"))
        assertTrue(jni.contains("GGML_OPENCL_FA_GMEM"))
        assertTrue(jni.contains("llama_state_seq_save_file"))
        assertTrue(jni.contains("llama_state_seq_load_file"))
        assertTrue(jni.contains("GGML_USE_HEXAGON"))
        assertEquals(1 shl 11, NativeLlamaBridge.CAP_HEXAGON_NPU)

        val manifestFile = File("src/main/AndroidManifest.xml").takeIf { it.exists() }
            ?: File("app/src/main/AndroidManifest.xml")
        assertTrue(manifestFile.readText().contains("libcdsprpc.so"))

        val gradleFile = File("build.gradle.kts").takeIf { it.exists() }
            ?: File("app/build.gradle.kts")
        val gradle = gradleFile.readText()
        assertTrue(gradle.contains("useLegacyPackaging = true"))
        assertTrue(gradle.contains("libggml-htp-*.so"))
    }
}
