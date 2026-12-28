package com.blueocean.ai

import com.blueocean.ai.engine.ChatTemplate
import com.blueocean.ai.engine.ModelCatalog
import com.blueocean.ai.engine.PromptBuilder
import com.blueocean.ai.engine.RepetitionGuard
import com.blueocean.ai.engine.ResponseCleaner
import com.blueocean.ai.hardware.SnapdragonProfileDetector
import com.blueocean.ai.search.CitationVerifier
import com.blueocean.ai.search.WebSearchEngine
import com.blueocean.ai.search.WebSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V206RegressionTestSuite {

    @Test
    fun qwen35TwoBModelIsConfiguredFastAndUsesChatMl() {
        val spec = ModelCatalog.byId(ModelCatalog.FAST_2B_VOICE_MODEL_ID)
        assertEquals("huihui-qwen3.5-2b-abliterated-q4_k_m", spec.id)
        assertTrue(spec.displayName.contains("Qwen3.5-2B", ignoreCase = true))
        assertTrue(spec.displayName.contains("Abliterated", ignoreCase = true))
        assertTrue("2B Q4_K_M must be much smaller than 1828 MB 3B model", spec.sizeMb in 1000..1350)
        assertEquals(ChatTemplate.CHATML, PromptBuilder.chatTemplateForModel(spec.id))

        val gb12 = 12L * 1024L * 1024L * 1024L
        val profile = SnapdragonProfileDetector.buildProfile("SM8650", gb12)
        assertEquals(ModelCatalog.FAST_2B_VOICE_MODEL_ID, profile.recommendedPrimaryModelId)
    }

    @Test
    fun responseCleanerPreservesNaturalDiscourseStarters() {
        val recipe = "First, preheat the oven to 350F.\nNext, mix the flour and sugar."
        assertEquals(recipe, ResponseCleaner.cleanForFinal(recipe, thinkingPreOpened = false))

        val explanation = "So, Python uses indentation for blocks. It keeps code clean."
        assertEquals(explanation, ResponseCleaner.cleanForFinal(explanation, thinkingPreOpened = false))

        val qa = "Question: What is 2+2?\nAnswer: 4"
        assertEquals(qa, ResponseCleaner.cleanForFinal(qa, thinkingPreOpened = false))
    }

    @Test
    fun repetitionGuardPreservesParallelListItemsAndCatchesRealLoops() {
        val parallel = "1. Choose Plan A if you want unlimited local storage.\n" +
            "2. Choose Plan B if you want unlimited cloud storage."
        assertEquals(parallel, RepetitionGuard.sanitize(parallel))

        val exactLoop = "This sentence is repeated exactly as a broken loop.\n" +
            "This sentence is repeated exactly as a broken loop.\n" +
            "This sentence is repeated exactly as a broken loop."
        val cleaned = RepetitionGuard.sanitize(exactLoop)
        assertEquals("This sentence is repeated exactly as a broken loop.", cleaned)
    }

    @Test
    fun citationVerifierPreservesCodeBracketsAndZeroIndex() {
        val sources = listOf(
            WebSource(1, "Source One", "https://example.com/1", "example.com", "Snippet 1", "Full 1", "Bing Web"),
            WebSource(2, "Source Two", "https://example.com/2", "example.com", "Snippet 2", "Full 2", "Bing Web")
        )
        val input = "See facts [1] and phantom [9]. Code: values = [10, 20] at index [0] and ```\narr[99]\n```"
        val res = CitationVerifier.verify(input, sources)
        assertTrue(res.sanitizedText.contains("[1]"))
        assertTrue(!res.sanitizedText.contains("phantom [9]"))
        assertTrue(res.sanitizedText.contains("values = [10, 20]"))
        assertTrue(res.sanitizedText.contains("index [0]"))
        assertTrue(res.sanitizedText.contains("arr[99]"))
    }

    @Test
    fun duckDuckGoLitePairsSnippetsWithoutMisalignment() {
        val html = """
            <table>
              <tr><td><a class="result-link" href="https://first.example.com/a">First Title</a></td></tr>
              <tr><td><a class="result-link" href="https://second.example.com/b">Second Title</a></td></tr>
              <tr><td class="result-snippet">Snippet for second result only.</td></tr>
            </table>
        """.trimIndent()
        val results = WebSearchEngine().parseDuckDuckGoLiteHtml(200, html, 5)
        assertEquals(2, results.size)
        assertEquals("", results[0].snippet)
        assertEquals("Snippet for second result only.", results[1].snippet)
    }

    @Test
    fun bingImagesParsesSingleQuotesHttpUpgradeAndShortTokens() {
        val html = """
            <a class="iusc" m='{&quot;murl&quot;:&quot;http://cdn.example.com/f1.jpg&quot;,&quot;t&quot;:&quot;F1 race car&quot;,&quot;purl&quot;:&quot;https://example.com/f1&quot;}'></a>
        """.trimIndent()
        val photos = WebSearchEngine().parseBingImagesAsyncHtml(html, "F1", 3)
        assertEquals(1, photos.size)
        assertEquals("https://cdn.example.com/f1.jpg", photos.first().imageUrl)
        assertEquals("F1 race car", photos.first().caption)
    }

    @Test
    fun wikimediaCommonsSortsByIndexAndSkipsUnsupportedExtensions() {
        val json = """
            {
              "query": {
                "pages": {
                  "10": {
                    "index": 2,
                    "title": "File:Second_Photo.jpg",
                    "imageinfo": [{"thumburl": "https://upload.wikimedia.org/second.jpg", "descriptionurl": "https://commons.wikimedia.org/second"}]
                  },
                  "20": {
                    "index": 1,
                    "title": "File:Bad_Scan.tiff",
                    "imageinfo": [{"thumburl": "https://upload.wikimedia.org/scan.tiff?width=800", "descriptionurl": "https://commons.wikimedia.org/scan"}]
                  }
                }
              }
            }
        """.trimIndent()
        val photo = WebSearchEngine().parseWikimediaCommonsJson(json, "Fallback")
        assertNotNull(photo)
        assertEquals("https://upload.wikimedia.org/second.jpg", photo?.imageUrl)
    }
}
