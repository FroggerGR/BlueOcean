package com.blueocean.ai

import com.blueocean.ai.engine.BlueOceanCoreRuntime
import com.blueocean.ai.hardware.SnapdragonProfileDetector
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V247NativeStabilityTestSuite {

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
    fun cmakeAndReleaseWorkflowEnable16KbSafeAdrenoOpenCl() {
        val cmake = readProjectFile("src/main/cpp/CMakeLists.txt")
        assertTrue(
            "CMakeLists.txt must enable BLUEOCEAN_ENABLE_OPENCL by default",
            cmake.contains("option(BLUEOCEAN_ENABLE_OPENCL \"Enable Qualcomm Adreno OpenCL GPU offload on ARM64\" ON)")
        )
        assertTrue(
            "CMakeLists.txt must disable 4KB-aligned prebuilt bin kernels to preserve 16KB page alignment",
            cmake.contains("set(GGML_OPENCL_USE_ADRENO_BIN_KERNELS OFF CACHE BOOL \"\" FORCE)")
        )
        assertTrue(
            "CMakeLists.txt must target OpenCL 200 for broad Adreno driver compatibility",
            cmake.contains("set(GGML_OPENCL_TARGET_VERSION 200 CACHE STRING \"\" FORCE)")
        )
        assertTrue(
            "CMakeLists.txt must keep GGML_VULKAN OFF",
            cmake.contains("set(GGML_VULKAN OFF CACHE BOOL \"\" FORCE)")
        )

        val workflow = readProjectFile("../.github/workflows/release.yml")
        assertTrue(
            "release.yml must pass -DBLUEOCEAN_ENABLE_OPENCL=ON",
            workflow.contains("-DBLUEOCEAN_ENABLE_OPENCL=ON")
        )
        assertFalse(
            "release.yml must not bundle 4KB-aligned libadreno-opencl-kernels.so",
            workflow.contains("libadreno-opencl-kernels.so")
        )
        assertFalse(
            "release.yml must not enable Vulkan or KleidiAI",
            workflow.contains("-DBLUEOCEAN_ENABLE_VULKAN=ON") || workflow.contains("-DBLUEOCEAN_ENABLE_KLEIDIAI=ON")
        )
    }

    @Test
    fun jniDisablesFlashAttnOnOpenClGemma4HasCpuFallbackAndAttachesBothThreadpools() {
        val cpp = readProjectFile("src/main/cpp/blueocean_jni.cpp")
        assertTrue(
            "blueocean_jni.cpp must disable FlashAttn when OpenCL GPU offload is active (Gemma 4 requirement)",
            cpp.contains("cp.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_DISABLED;")
        )
        assertTrue(
            "blueocean_jni.cpp must gracefully fall back to CPU if OpenCL context init fails",
            cpp.contains("if (g_ctx == nullptr && gpuOffloadActive)")
        )
        assertTrue(
            "blueocean_jni.cpp must attach threadpools only when both decode and batch pools succeed",
            cpp.contains("if (g_threadpool_decode != nullptr && g_threadpool_batch != nullptr)")
        )
        assertFalse(
            "blueocean_jni.cpp must not keep dead CAP_VULKAN_GPU/CAP_HEXAGON_NPU/CAP_KLEIDIAI symbols",
            cpp.contains("CAP_VULKAN_GPU") || cpp.contains("CAP_HEXAGON_NPU") || cpp.contains("CAP_KLEIDIAI")
        )
    }

    @Test
    fun coreRuntimeSetsOpenClCacheDirAndSafeContextCeilings() {
        val runtime = readProjectFile("src/main/java/com/blueocean/ai/engine/BlueOceanCoreRuntime.kt")
        assertTrue(
            "BlueOceanCoreRuntime must configure OpenCL kernel cache dir before loading models",
            runtime.contains("openClCacheDir?.let { llamaBridge.setCacheDir(it) }")
        )
        val profile12Gb = SnapdragonProfileDetector.buildProfile("SM8750", 12L * 1024 * 1024 * 1024)
        val profile16Gb = SnapdragonProfileDetector.buildProfile("SM8750", 16L * 1024 * 1024 * 1024)
        assertTrue(BlueOceanCoreRuntime.safeMaxContextTokens(profile12Gb) <= 8192)
        assertTrue(BlueOceanCoreRuntime.safeMaxContextTokens(profile16Gb) <= 16384)
    }
}
