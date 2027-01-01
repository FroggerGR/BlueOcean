package com.blueocean.ai

import com.blueocean.ai.engine.overlay.CognitiveOverlayEngine
import com.blueocean.ai.search.WebSearchEngine
import com.blueocean.ai.search.WebSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V246CrashHardeningTestSuite {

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
    fun jniGuardsEmptyTokensAndUsesTryToLock() {
        val cpp = readProjectFile("src/main/cpp/blueocean_jni.cpp")
        assertTrue(
            "blueocean_jni.cpp must guard tokens.empty() before KV/prefill/sampling",
            cpp.contains("if (tokens.empty())")
        )
        assertTrue(
            "nativeUpdateThreads must use std::try_to_lock to avoid deadlocking Main/caller",
            cpp.contains("std::try_to_lock")
        )
    }

    @Test
    fun viewModelUsesMonotonicEntryIdsAndCoroutineErrorRecovery() {
        val vm = readProjectFile("src/main/java/com/blueocean/ai/ui/BlueOceanViewModel.kt")
        assertTrue(
            "BlueOceanViewModel must define nextEntryId() using AtomicLong",
            vm.contains("private fun nextEntryId(): Long = entryIdCounter.incrementAndGet()")
        )
        assertFalse(
            "BlueOceanViewModel must not assign raw System.currentTimeMillis() to entryId",
            vm.contains("val entryId = System.currentTimeMillis()")
        )
        assertFalse(
            "ViewModel must not use !! on triggeredSearchQuery",
            vm.contains("triggeredSearchQuery!!")
        )
        assertTrue(
            "Interactive jobs must catch Throwable to prevent uncaught coroutine crashes",
            vm.contains("catch (t: Throwable)")
        )
    }

    @Test
    fun webSearchAndCognitiveOverlaySafelyHandleNullFields() {
        val photos = WebSearchEngine().selectBestPhotos(
            sources = listOf(
                WebSource(1, "No Image", "https://example.com", "example.com", "test", "test", "Test", imageUrl = null),
                WebSource(2, "Blank Image", "https://example.com/2", "example.com", "test", "test", "Test", imageUrl = "  ")
            )
        )
        assertTrue("selectBestPhotos should ignore null/blank imageUrls safely", photos.isEmpty())

        val emptyBest = CognitiveOverlayEngine.selectBestCandidate(emptyList())
        assertEquals("", emptyBest.text)
    }
}
