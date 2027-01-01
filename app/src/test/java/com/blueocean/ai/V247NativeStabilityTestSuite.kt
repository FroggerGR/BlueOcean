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
    fun cmakeAndReleaseWorkflowDisableExperimentalOpenClVulkanAndKleidiAi() {
        val cmake = readProjectFile("src/main/cpp/CMakeLists.txt")
        assertTrue(
            "CMakeLists.txt must default BLUEOCEAN_ENABLE_KLEIDIAI to OFF",
            cmake.contains("option(BLUEOCEAN_ENABLE_KLEIDIAI \"Enable Arm KleidiAI microkernels on ARM64\" OFF)")
        )
        assertTrue(
            "CMakeLists.txt must default BLUEOCEAN_ENABLE_OPENCL to OFF",
            cmake.contains("option(BLUEOCEAN_ENABLE_OPENCL \"Enable Qualcomm Adreno OpenCL GPU offload on ARM64\" OFF)")
        )
        assertTrue(
            "CMakeLists.txt must keep GGML_VULKAN OFF",
            cmake.contains("set(GGML_VULKAN OFF CACHE BOOL \"\" FORCE)")
        )

        val workflow = readProjectFile("../.github/workflows/release.yml")
        assertTrue(
            "release.yml must pass -DBLUEOCEAN_ENABLE_VULKAN=OFF",
            workflow.contains("-DBLUEOCEAN_ENABLE_VULKAN=OFF")
        )
        assertTrue(
            "release.yml must pass -DBLUEOCEAN_ENABLE_OPENCL=OFF",
            workflow.contains("-DBLUEOCEAN_ENABLE_OPENCL=OFF")
        )
        assertTrue(
            "release.yml must pass -DBLUEOCEAN_ENABLE_KLEIDIAI=OFF",
            workflow.contains("-DBLUEOCEAN_ENABLE_KLEIDIAI=OFF")
        )
        assertFalse(
            "release.yml must not enable Vulkan or KleidiAI",
            workflow.contains("-DBLUEOCEAN_ENABLE_VULKAN=ON") || workflow.contains("-DBLUEOCEAN_ENABLE_KLEIDIAI=ON")
        )
    }

    @Test
    fun jniUsesUbatch256AndNoDualThreadpoolAttachment() {
        val cpp = readProjectFile("src/main/cpp/blueocean_jni.cpp")
        assertTrue(
            "blueocean_jni.cpp must cap n_ubatch to 256u",
            cpp.contains("cparams.n_ubatch = std::min<uint32_t>(cparams.n_batch, 256u);")
        )
        assertFalse(
            "blueocean_jni.cpp must not attach dual ggml_threadpool_new pools",
            cpp.contains("llama_attach_threadpool(")
        )
    }

    @Test
    fun safeMaxContextTokensAvoidsExcessiveLmkdPressure() {
        val profile12Gb = SnapdragonProfileDetector.buildProfile("SM8750", 12L * 1024 * 1024 * 1024)
        val profile16Gb = SnapdragonProfileDetector.buildProfile("SM8750", 16L * 1024 * 1024 * 1024)
        assertTrue(BlueOceanCoreRuntime.safeMaxContextTokens(profile12Gb) <= 8192)
        assertTrue(BlueOceanCoreRuntime.safeMaxContextTokens(profile16Gb) <= 16384)
    }
}
